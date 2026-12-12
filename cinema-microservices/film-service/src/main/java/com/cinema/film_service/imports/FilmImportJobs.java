package com.cinema.film_service.imports;

import com.cinema.film_service.repository.FilmRepository;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Slf4j
class FilmImportJobs {
    private final ImportedFilmRepository drafts;
    private final DuplicateFilmSourceRepository duplicates;
    private final FilmRepository films;
    private final int limit;
    private volatile ManualRun manualRun = new ManualRun(false, null, null);

    FilmImportJobs(ImportedFilmRepository drafts, DuplicateFilmSourceRepository duplicates,
                   FilmRepository films, @Value("${film.import.limit}") int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("film.import.limit must be between 1 and 100");
        this.drafts = drafts;
        this.duplicates = duplicates;
        this.films = films;
        this.limit = limit;
    }

    @Scheduled(cron = "${film.import.cinestar-cron:0 0 0 * * *}", zone = "Asia/Ho_Chi_Minh",
            scheduler = "filmImportScheduler")
    void importCinestar() {
        run(FilmImportSource.CINESTAR, FilmImportSource::fetch);
    }

    @Scheduled(cron = "${film.import.cgv-cron:0 0 0 * * *}", zone = "Asia/Ho_Chi_Minh",
            scheduler = "filmImportScheduler")
    void importCgv() {
        run(FilmImportSource.CGV, FilmImportSource::fetch);
    }

    ImportResult run(FilmImportSource source, FilmImportSource.PageLoader loader) {
        return run(source, loader, limit);
    }

    private ImportResult run(FilmImportSource source, FilmImportSource.PageLoader loader, int detailLimit) {
        var failures = new AtomicInteger();
        var candidates = source.discover(loader, error -> {
            failures.incrementAndGet();
            log.warn("Could not read {} film listing: {}", source, error.getMessage());
        });
        var urls = new HashSet<>(drafts.findSourceUrls());
        urls.addAll(duplicates.findSourceUrls());
        var catalog = new HashMap<String, Map<UUID, Set<String>>>();
        for (var member : films.findActiveCast()) {
            var cast = catalog.computeIfAbsent(FilmImportSource.titleKey(member.getTitle()), ignored -> new HashMap<>())
                    .computeIfAbsent(member.getFilmId(), ignored -> new HashSet<>());
            if (member.getActorName() != null) cast.add(FilmImportSource.titleKey(member.getActorName()));
        }
        int requested = 0;
        int saved = 0;
        for (var candidate : candidates) {
            if (urls.contains(candidate.url())) continue;
            if (requested >= detailLimit) break;
            requested++;
            try {
                ImportedFilm draft = source.read(candidate, loader);
                Set<String> cast = castKeys(draft.getActors());
                var catalogMatches = catalog.getOrDefault(draft.getTitleKey(), Map.of()).values();
                var draftMatches = drafts.findByTitleKey(draft.getTitleKey());
                boolean duplicate = catalogMatches.stream()
                        .anyMatch(known -> sameCast(cast, known))
                        || draftMatches.stream()
                                .anyMatch(known -> sameCast(cast, castKeys(known.getActors())));
                if (duplicate) {
                    duplicates.save(new DuplicateFilmSource(candidate.url()));
                    continue;
                }
                if (!complete(draft)) continue;
                if (!catalogMatches.isEmpty() || !draftMatches.isEmpty()) draft.markPossibleDuplicate();
                drafts.saveAndFlush(draft);
                saved++;
            } catch (IOException ex) {
                failures.incrementAndGet();
                log.warn("Could not read {} film detail {}: {}", source, candidate.url(), ex.getMessage());
            } catch (DataIntegrityViolationException ex) {
                if (!drafts.findSourceUrls().contains(candidate.url()) && !duplicates.existsById(candidate.url())) {
                    throw ex;
                }
            }
        }
        log.info("{} film import: {} listings, {} detail requests, {} new drafts", source, candidates.size(), requested, saved);
        return new ImportResult(requested, saved, failures.get());
    }

    ManualRun manualRun() {
        return manualRun;
    }

    synchronized void requestManualRun(Executor executor) {
        if (manualRun.running()) return;
        manualRun = new ManualRun(true, null, null);
        try {
            executor.execute(() -> {
                int cinestarLimit = (limit + 1) / 2;
                ImportResult cinestar = runForPreview(FilmImportSource.CINESTAR, cinestarLimit);
                ImportResult cgv = runForPreview(FilmImportSource.CGV, limit - cinestarLimit);
                manualRun = new ManualRun(false, cinestar, cgv);
            });
        } catch (RuntimeException ex) {
            manualRun = new ManualRun(false, null, null);
            throw ex;
        }
    }

    private ImportResult runForPreview(FilmImportSource source, int detailLimit) {
        if (detailLimit == 0) return new ImportResult(0, 0, 0);
        try {
            return run(source, FilmImportSource::fetch, detailLimit);
        } catch (RuntimeException ex) {
            log.error("Manual film import failed for {}", source, ex);
            return new ImportResult(0, 0, 1);
        }
    }

    record ImportResult(int detailsFetched, int draftsAdded, int failures) {}

    record ManualRun(boolean running, ImportResult cinestar, ImportResult cgv) {}

    private static boolean complete(ImportedFilm draft) {
        return Stream.of(draft.getTitle(), draft.getDirector(), draft.getActors(), draft.getGenres(),
                        draft.getDuration(), draft.getCountry(), draft.getLanguage(), draft.getAgeRating(),
                        draft.getReleaseDate(), draft.getDescription(), draft.getPosterUrl(), draft.getTrailerUrl())
                .allMatch(value -> value != null && !value.isBlank())
                && !draft.getActors().endsWith("...") && !draft.getActors().endsWith("…")
                && draft.getAgeRating().matches("(?i)^(?:T0|T13|T16|T18|P|K|C)\\b.*");
    }

    private static Set<String> castKeys(String actors) {
        if (actors == null) return Set.of();
        return Stream.of(actors.split("[,;]")).map(FilmImportSource::titleKey)
                .filter(name -> !name.isBlank()).collect(Collectors.toSet());
    }

    private static boolean sameCast(Set<String> first, Set<String> second) {
        int minimumOverlap = Math.min(2, Math.min(first.size(), second.size()));
        return minimumOverlap > 0
                && first.stream().filter(second::contains).limit(minimumOverlap).count() == minimumOverlap;
    }
}
