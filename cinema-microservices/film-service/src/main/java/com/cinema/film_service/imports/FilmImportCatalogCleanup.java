package com.cinema.film_service.imports;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
@Slf4j
class FilmImportCatalogCleanup {
    private final FilmImportCatalog catalog;
    private final NamedParameterJdbcTemplate jdbc;

    @Scheduled(cron = "${film.import.catalog-cleanup-cron:0 5 0 * * *}", zone = "Asia/Ho_Chi_Minh",
            scheduler = "filmImportScheduler")
    @Transactional
    public void removeOrphans() {
        catalog.lockCatalog();
        LocalDateTime now = LocalDateTime.now();
        int types = remove("film_types", "film_types_link", "film_type_id", "film_import_prepared_types", "type_id", now);
        int actors = remove("actors", "film_actors_link", "actor_id", "film_import_prepared_actors", "actor_id", now);
        log.info("Film import cleanup retired {} actors and {} genres", actors, types);
    }

    private int remove(String table, String filmLink, String filmIdColumn, String draftLink,
                       String draftIdColumn, LocalDateTime now) {
        String eligible = """
                item.import_prepared = true and item.is_deleted = false and item.time_created < :cutoff
                and not exists (select 1 from %s link where link.%s = item.id)
                and not exists (
                    select 1 from %s link
                    join film_import_drafts draft on draft.id = link.draft_id
                    where link.%s = item.id and draft.reviewed_at is null
                )
                """.formatted(filmLink, filmIdColumn, draftLink, draftIdColumn);
        var candidates = jdbc.queryForList("select item.id from " + table + " item where " + eligible
                + " for update of item skip locked", Map.of("cutoff", now.minusDays(7)), UUID.class);
        if (candidates.isEmpty()) return 0;

        // Recheck after locking so a film association committed during candidate selection is retained.
        return jdbc.update("update " + table + " item set is_deleted = true, time_updated = :now where item.id in (:ids) and "
                + eligible, Map.of("now", now, "ids", candidates, "cutoff", now.minusDays(7)));
    }
}
