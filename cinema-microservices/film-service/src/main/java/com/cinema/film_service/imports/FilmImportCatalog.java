package com.cinema.film_service.imports;

import com.cinema.exception.BusinessException;
import com.cinema.exception.ErrorCode;
import com.cinema.film_service.dto.request.CreateFilmRequest;
import com.cinema.film_service.entity.Actor;
import com.cinema.film_service.entity.FilmType;
import com.cinema.film_service.repository.ActorRepository;
import com.cinema.film_service.repository.FilmTypeRepository;
import java.text.Normalizer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class FilmImportCatalog {
    private final ActorRepository actors;
    private final FilmTypeRepository types;
    private final JdbcTemplate jdbc;

    PreparedCatalog prepare(ImportedFilm draft) {
        lockCatalog();
        var cast = names(draft.getActors()).stream().map(this::resolveActor).toList();
        var genres = names(draft.getGenres()).stream().map(this::resolveType).toList();
        draft.trackPreparedCatalog(cast.stream().map(CatalogOption::id).toList(),
                genres.stream().map(CatalogOption::id).toList());
        return new PreparedCatalog(cast, genres);
    }

    void resolveMissingSelections(ImportedFilm draft, CreateFilmRequest film) {
        boolean importActors = film.getActorIds() == null || film.getActorIds().isEmpty();
        boolean importTypes = film.getTypeIds() == null || film.getTypeIds().isEmpty();
        if (!importActors && !importTypes) return;

        lockCatalog();
        if (importActors) {
            film.setActorIds(names(draft.getActors()).stream().map(this::resolveActor).map(CatalogOption::id).toList());
        }
        if (importTypes) {
            film.setTypeIds(names(draft.getGenres()).stream().map(this::resolveType).map(CatalogOption::id).toList());
        }
    }

    void lockCatalog() {
        jdbc.execute("select pg_advisory_xact_lock(78243161529)");
    }

    private CatalogOption resolveActor(String name) {
        var matches = actors.findAllByNameIgnoreCaseAndIsDeletedFalse(name);
        if (matches.size() > 1) throw new BusinessException(ErrorCode.FILM_IMPORT_AMBIGUOUS_ACTOR);
        Actor actor = matches.isEmpty() ? actors.save(Actor.builder().name(name).importPrepared(true).build()) : matches.get(0);
        return new CatalogOption(actor.getId(), actor.getName());
    }

    private CatalogOption resolveType(String name) {
        FilmType type = types.findByNameIgnoreCaseAndIsDeletedFalse(name)
                .orElseGet(() -> types.save(FilmType.builder().name(name).importPrepared(true).build()));
        return new CatalogOption(type.getId(), type.getName());
    }

    private static List<String> names(String value) {
        var names = new LinkedHashMap<String, String>();
        for (String part : value.split("[,;]")) {
            String name = Normalizer.normalize(part.strip().replaceAll("\\s+", " "), Normalizer.Form.NFC);
            if (name.isBlank()) continue;
            if (name.length() > 255) throw new BusinessException(ErrorCode.INVALID_INPUT);
            names.putIfAbsent(name.toLowerCase(Locale.ROOT), name);
        }
        return List.copyOf(names.values());
    }

    record CatalogOption(UUID id, String name) {}

    record PreparedCatalog(List<CatalogOption> actors, List<CatalogOption> types) {}
}
