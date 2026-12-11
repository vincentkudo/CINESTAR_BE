package com.cinema.film_service.search;

import com.cinema.dto.request.FilterField;
import com.cinema.dto.request.SortField;
import com.cinema.dto.response.CursorPageResponse;
import com.cinema.exception.BusinessException;
import com.cinema.exception.ErrorCode;
import com.cinema.film_service.dto.request.FilmCursorPageRequest;
import com.cinema.film_service.dto.request.FilmField;
import com.cinema.film_service.dto.response.FilmResponse;
import com.cinema.text.SearchTextUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

@Component
@ConditionalOnProperty(name = {"film.search.enabled", "film.search.read-enabled"})
@RequiredArgsConstructor
@Slf4j
public class ElasticsearchFilmSearch {
    private final FilmSearchIndex index;
    private final FilmIndexCursor cursors;
    private final FilmSearchSync sync;
    private final JsonMapper json;
    private final Semaphore fallbackSlots = new Semaphore(2);

    public static boolean isIndexCursor(String cursor) {
        return cursor != null && cursor.startsWith(FilmIndexCursor.PREFIX);
    }

    public CursorPageResponse<FilmResponse> search(FilmCursorPageRequest request, List<SortField<FilmField>> sort,
            List<FilterField<FilmField>> filters, String viewer, Supplier<CursorPageResponse<FilmResponse>> postgres) {
        String token = request.getCursor();
        boolean continuation = isIndexCursor(token);
        List<Map<String, ?>> clauses = filters(filters);
        boolean supported = clauses != null && request.getNormalizedKeyword() == null
                && sort.size() == 2 && sort.get(1).getField() == FilmField.ID
                && List.of(FilmField.TIME_CREATED, FilmField.RELEASE_DATE).contains(sort.get(0).getField());
        if (!supported || (token != null && !token.isBlank() && !continuation)) {
            if (continuation) {
                throw expired();
            }
            return postgres.get();
        }

        if (sync.isReadable()) {
            try {
                return page(request, sort, clauses, viewer);
            } catch (FilmSearchIndex.Unavailable exception) {
                log.debug("Film index read failed", exception);
                if (continuation && exception.status() != 404) {
                    throw new BusinessException(ErrorCode.FILM_SERVICE_ERROR);
                }
            }
        }
        if (continuation) {
            throw expired();
        }
        if (!fallbackSlots.tryAcquire()) {
            throw new BusinessException(ErrorCode.FILM_SERVICE_ERROR);
        }
        try {
            return postgres.get();
        } finally {
            fallbackSlots.release();
        }
    }

    private CursorPageResponse<FilmResponse> page(FilmCursorPageRequest request, List<SortField<FilmField>> sort,
            List<Map<String, ?>> clauses, String viewer) {
        int size = request.getSizeOrDefault();
        String fingerprint = cursors.fingerprint(List.of(clauses, sort, size, viewer));
        var position = isIndexCursor(request.getCursor()) ? cursors.decode(request.getCursor(), fingerprint) : null;
        boolean backwards = position != null && position.backwards();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("pit", Map.of("id", position == null ? index.openPit() : position.pit(), "keep_alive", "2m"));
        body.put("size", size + 1);
        body.put("track_total_hits", false);
        body.put("_source", List.of("film"));
        body.put("query", Map.of("bool", Map.of("filter", clauses)));
        SortField<FilmField> first = sort.get(0);
        boolean descending = "DESC".equalsIgnoreCase(first.getDirection());
        body.put("sort", List.of(
                Map.of(first.getField().getEntityField(), descending ^ backwards ? "desc" : "asc"),
                Map.of("id", backwards ? "desc" : "asc"),
                Map.of("_shard_doc", backwards ? "desc" : "asc")));
        if (position != null) {
            body.put("search_after", position.after());
        }

        JsonNode result = index.search(body);
        String pit = result.path("pit_id").asText();
        List<JsonNode> hits = new ArrayList<>();
        result.path("hits").path("hits").forEach(hits::add);
        boolean extra = hits.size() > size;
        if (extra) {
            hits.remove(size);
        }
        if (backwards) {
            Collections.reverse(hits);
        }
        boolean next = !hits.isEmpty() && (backwards || extra);
        boolean previous = !hits.isEmpty() && (backwards ? extra : position != null);
        if (!next && !previous && position == null) {
            try {
                index.closePit(pit);
            } catch (FilmSearchIndex.Unavailable exception) {
                log.debug("Unable to close film search PIT before it expires", exception);
            }
        }
        List<FilmResponse> films = hits.stream()
                .map(hit -> json.treeToValue(hit.path("_source").path("film"), FilmResponse.class))
                .toList();
        return CursorPageResponse.<FilmResponse>builder().data(films).size(films.size()).hasNext(next)
                .nextCursor(next ? cursors.encode(new FilmIndexCursor.Position(pit, fingerprint, false,
                        hits.get(hits.size() - 1).path("sort"))) : null)
                .prevCursor(previous ? cursors.encode(new FilmIndexCursor.Position(pit, fingerprint, true,
                        hits.get(0).path("sort"))) : null)
                .build();
    }

    private List<Map<String, ?>> filters(List<FilterField<FilmField>> requests) {
        List<Map<String, ?>> clauses = new ArrayList<>();
        clauses.add(Map.of("term", Map.of("deleted", false)));
        for (FilterField<FilmField> request : requests) {
            Map<String, ?> clause = request == null ? null : translate(request);
            if (clause == null) {
                return null;
            }
            clauses.add(clause);
        }
        return clauses;
    }

    private Map<String, ?> translate(FilterField<FilmField> filter) {
        if (filter.getField() == null || filter.getOperator() == null || filter.getValue() == null) {
            return null;
        }
        FilmField field = filter.getField();
        String name = field.getEntityField();
        String operator = filter.getOperator();
        Object value = filter.getValue();
        if (field == FilmField.TITLE && "LIKE".equals(operator) && value instanceof String text) {
            // Preserve SQL wildcard behavior through the existing PostgreSQL path.
            if (text.isBlank() || text.chars().anyMatch(ch -> ch == '%' || ch == '_' || ch == '\\')) {
                return null;
            }
            String term = SearchTextUtils.normalize(text).replace("*", "\\*").replace("?", "\\?");
            return Map.of("wildcard", Map.of("title", "*" + term + "*"));
        }
        if (field == FilmField.STATUS || field == FilmField.AGE_RATING || field == FilmField.ID) {
            return exact(field, name, operator, value);
        }
        if (field == FilmField.RELEASE_DATE) {
            return switch (operator) {
                case "GTE", "LTE" -> Map.of("range", Map.of(name, Map.of(
                        operator.equals("GTE") ? "gte" : "lte", convert(field, value))));
                case "BETWEEN" -> value instanceof List<?> pair && pair.size() == 2 ? dateRange(pair) : null;
                default -> null;
            };
        }
        return null;
    }

    private Map<String, ?> exact(FilmField field, String name, String operator, Object value) {
        if ("EQ".equals(operator)) {
            return Map.of("term", Map.of(name, convert(field, value)));
        }
        if ("IN".equals(operator) && value instanceof Collection<?> values && values.size() <= 10_000) {
            if (values.isEmpty()) {
                throw new BusinessException(ErrorCode.INVALID_INPUT);
            }
            List<String> terms = values.stream()
                    .map(item -> convert(field, item))
                    .distinct().sorted().toList();
            return Map.of("terms", Map.of(name, terms));
        }
        return null;
    }

    private static BusinessException expired() {
        return new BusinessException(ErrorCode.FILM_SEARCH_CURSOR_EXPIRED);
    }

    private Map<String, ?> dateRange(List<?> pair) {
        LocalDate first = (LocalDate) FilmField.convertValue(pair.get(0) == null ? null : pair.get(0).toString(), LocalDate.class);
        LocalDate second = (LocalDate) FilmField.convertValue(pair.get(1) == null ? null : pair.get(1).toString(), LocalDate.class);
        if (first.isAfter(second)) {
            return Map.of("range", Map.of("releaseDate", Map.of("gte", second.toString(), "lte", first.toString())));
        }
        return Map.of("range", Map.of("releaseDate", Map.of("gte", first.toString(), "lte", second.toString())));
    }

    private static String convert(FilmField field, Object value) {
        return FilmField.convertValue(value == null ? null : value.toString(), field.getDataType()).toString();
    }
}
