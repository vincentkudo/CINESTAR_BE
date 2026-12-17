package com.cinema.film_service.search;

import com.cinema.film_service.mapper.FilmMapper;
import com.cinema.film_service.repository.FilmRepository;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.backoff.FixedBackOff;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("film.search.enabled")
@EnableScheduling
@Slf4j
class FilmSearchSync {
    private final JdbcTemplate jdbc;
    private final FilmSearchIndex index;
    private final FilmRepository films;
    private final FilmMapper mapper;
    private final KafkaTemplate<String, String> kafka;
    private final TransactionTemplate transaction;
    private final TransactionTemplate snapshot;
    private final String topic;
    private final int replicas;
    private final int maxLagSeconds;
    private volatile boolean initialized;
    private volatile boolean aliasPublished;
    private volatile Instant readableUntil = Instant.EPOCH;

    FilmSearchSync(JdbcTemplate jdbc, FilmSearchIndex index, FilmRepository films,
            FilmMapper mapper, KafkaTemplate<String, String> kafka, PlatformTransactionManager manager,
            @Value("${film.search.topic}") String topic, @Value("${film.search.replicas}") int replicas,
            @Value("${film.search.max-lag-seconds}") int maxLagSeconds) {
        this.jdbc = jdbc;
        this.index = index;
        this.films = films;
        this.mapper = mapper;
        this.kafka = kafka;
        this.transaction = new TransactionTemplate(manager);
        this.snapshot = new TransactionTemplate(manager);
        this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.snapshot.setReadOnly(true);
        this.topic = topic;
        this.replicas = replicas;
        this.maxLagSeconds = maxLagSeconds;
    }

    @Bean
    NewTopic filmSearchTopic() {
        return TopicBuilder.name(topic).partitions(1).replicas(1).build();
    }

    @Bean
    DefaultErrorHandler filmSearchKafkaErrorHandler() {
        return new DefaultErrorHandler(new FixedBackOff(2000, FixedBackOff.UNLIMITED_ATTEMPTS));
    }

    boolean isReadable() {
        return Instant.now().isBefore(readableUntil);
    }

    @Scheduled(fixedDelayString = "${film.search.sync-delay-ms}", initialDelay = 1000)
    void sync() {
        try {
            if (!initialized) {
                initialize();
            }
            updateReadiness();
            publish();
        } catch (RuntimeException exception) {
            log.warn("Film index sync pending: {}", exception.getMessage());
        }
    }

    private void initialize() {
        index.ensureIndex(replicas);
        String generation = index.generation();
        transaction.executeWithoutResult(status -> {
            jdbc.execute("SELECT pg_advisory_xact_lock(892244071)");
            var setup = new ResourceDatabasePopulator(new ClassPathResource("film-search-outbox.sql"));
            setup.setSeparator("^^^");
            jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
                setup.populate(connection);
                return null;
            });
            jdbc.update("DELETE FROM film_search_generation WHERE index_name <> ?", generation);
            int first = jdbc.update("INSERT INTO film_search_generation VALUES (?) ON CONFLICT DO NOTHING", generation);
            if (first > 0) {
                jdbc.update("""
                        INSERT INTO film_search_outbox (film_id, revision)
                        SELECT id, nextval('film_search_revision') FROM films ON CONFLICT DO NOTHING
                        """);
                jdbc.update("UPDATE film_search_outbox SET published_revision = 0, indexed_revision = 0");
            }
        });
        initialized = true;
    }

    private void updateReadiness() {
        Boolean pending = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM film_search_outbox
                  WHERE revision > indexed_revision AND queued_at < clock_timestamp() - make_interval(secs => ?))
                """, Boolean.class, aliasPublished ? maxLagSeconds : 0);
        if (Boolean.TRUE.equals(pending)) {
            readableUntil = Instant.EPOCH;
            return;
        }
        if (!aliasPublished) {
            index.publishAlias();
            aliasPublished = true;
            log.info("Film search alias ready");
        }
        readableUntil = Instant.now().plus(Duration.ofSeconds(10));
    }

    private void publish() {
        // Publish outside a database lock. Concurrent relays may send duplicates, which are versioned.
        List<Pending> batch = jdbc.query("""
                SELECT film_id, revision FROM film_search_outbox
                WHERE revision > published_revision
                   OR (revision > indexed_revision AND published_at < clock_timestamp() - interval '1 minute')
                ORDER BY queued_at, film_id LIMIT 100
                """, (row, number) -> new Pending(row.getObject(1, UUID.class), row.getLong(2)));
        var sends = batch.stream().map(item -> kafka.send(topic, item.id().toString(), item.id().toString())).toList();
        CompletableFuture.allOf(sends.toArray(CompletableFuture[]::new)).orTimeout(5, TimeUnit.SECONDS).join();
        if (!batch.isEmpty()) {
            jdbc.batchUpdate("""
                    UPDATE film_search_outbox SET published_revision = ?, published_at = clock_timestamp()
                    WHERE film_id = ? AND published_revision <= ?
                    """, batch, 100, (statement, item) -> {
                statement.setLong(1, item.revision());
                statement.setObject(2, item.id());
                statement.setLong(3, item.revision());
            });
        }
    }

    @KafkaListener(topics = "${film.search.topic}", groupId = "film-index-${film.search.index}")
    void index(List<String> events) {
        if (!initialized) {
            throw new IllegalStateException("Film index is starting");
        }
        List<UUID> ids = events.stream().map(UUID::fromString).distinct().toList();
        List<FilmSearchIndex.Document> documents = snapshot.execute(status -> ids.stream()
                .map(this::document).flatMap(java.util.Optional::stream).toList());
        if (documents == null || documents.isEmpty()) {
            return;
        }
        index.index(documents);
        jdbc.batchUpdate("""
                UPDATE film_search_outbox SET indexed_revision = greatest(indexed_revision, ?)
                WHERE film_id = ?
                """, documents, 100, (statement, doc) -> {
            statement.setLong(1, doc.revision());
            statement.setObject(2, UUID.fromString(doc.id()));
        });
    }

    private java.util.Optional<FilmSearchIndex.Document> document(UUID id) {
        return jdbc.query("""
                SELECT revision FROM film_search_outbox WHERE film_id = ? AND revision > indexed_revision
                """, (row, number) -> row.getLong(1), id).stream().findFirst()
                .map(revision -> new FilmSearchIndex.Document(id.toString(), revision, films.findById(id)
                        .filter(film -> !Boolean.TRUE.equals(film.getIsDeleted())).map(mapper::toResponse).orElse(null)));
    }

    private record Pending(UUID id, long revision) {}
}
