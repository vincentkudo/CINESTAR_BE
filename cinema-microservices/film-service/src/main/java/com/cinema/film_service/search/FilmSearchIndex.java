package com.cinema.film_service.search;

import com.cinema.film_service.dto.response.FilmResponse;
import com.cinema.text.SearchTextUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

@Component
@ConditionalOnProperty("film.search.enabled")
class FilmSearchIndex {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build();
    private final JsonMapper json;
    private final URI endpoint;
    private final String apiKey;
    private final String index;
    private final String alias;

    FilmSearchIndex(JsonMapper json, @Value("${film.search.url}") URI endpoint,
                    @Value("${film.search.api-key}") String apiKey,
                    @Value("${film.search.index}") String index) {
        if (!index.matches("[a-z][a-z0-9-]+-v[0-9]+")) {
            throw new IllegalArgumentException("Film search index must end with a version such as -v1");
        }
        this.json = json;
        this.endpoint = endpoint;
        this.apiKey = apiKey;
        this.index = index;
        this.alias = index.replaceFirst("-v[0-9]+$", "-read");
    }

    String generation() {
        String uuid = request("GET", "/" + index + "/_settings?flat_settings=true", null)
                .path(index).path("settings").path("index.uuid").asText();
        if (uuid.isBlank()) {
            throw new Unavailable(503);
        }
        return index + ":" + uuid;
    }

    void ensureIndex(int replicas) {
        if (exchange("HEAD", "/" + index, null, null).statusCode() == 200) {
            return;
        }
        Map<String, Object> properties = Map.of(
                "id", Map.of("type", "keyword"),
                "title", Map.of("type", "wildcard"),
                "releaseDate", Map.of("type", "date", "format", "strict_date"),
                "timeCreated", Map.of("type", "date_nanos", "format", "strict_date_optional_time_nanos"),
                "status", Map.of("type", "keyword"),
                "ageRating", Map.of("type", "keyword"),
                "deleted", Map.of("type", "boolean"),
                "film", Map.of("type", "object", "enabled", false));
        var created = exchange("PUT", "/" + index, json.writeValueAsString(Map.of(
                "settings", Map.of("number_of_shards", 1, "number_of_replicas", replicas),
                "mappings", Map.of("dynamic", "strict", "properties", properties))), "application/json");
        if (created.statusCode() != 200 && !created.body().contains("resource_already_exists_exception")) {
            throw new Unavailable(created.statusCode());
        }
    }

    void publishAlias() {
        if (exchange("HEAD", "/" + index + "/_alias/" + alias, null, null).statusCode() == 200) {
            return;
        }
        request("POST", "/_aliases", Map.of("actions", List.of(
                Map.of("remove", Map.of("index", alias.replace("-read", "-v*"), "alias", alias, "must_exist", false)),
                Map.of("add", Map.of("index", index, "alias", alias)))));
    }

    String openPit() {
        return request("POST", "/" + alias + "/_pit?keep_alive=2m", null).path("id").asText();
    }

    void closePit(String pit) {
        request("DELETE", "/_pit", Map.of("id", pit));
    }

    JsonNode search(Map<String, Object> body) {
        JsonNode result = request("POST", "/_search?allow_partial_search_results=false", body);
        if (result.path("timed_out").asBoolean() || result.path("_shards").path("failed").asInt() > 0) {
            throw new Unavailable(503);
        }
        return result;
    }

    void index(List<Document> documents) {
        StringBuilder body = new StringBuilder();
        for (Document doc : documents) {
            body.append(json.writeValueAsString(Map.of("index", Map.of(
                    "_id", doc.id(), "version", doc.revision(), "version_type", "external")))).append('\n');
            FilmResponse film = doc.film();
            Map<String, Object> source = film == null ? Map.of("id", doc.id(), "deleted", true) : Map.of(
                    "id", doc.id(), "deleted", false, "title", SearchTextUtils.normalize(film.getTitle()),
                    "releaseDate", film.getReleaseDate().toString(), "timeCreated", film.getTimeCreated().toString(),
                    "status", film.getStatus().name(), "ageRating", film.getAgeRating().name(), "film", film);
            body.append(json.writeValueAsString(source)).append('\n');
        }
        JsonNode bulk = read(exchange("POST", "/" + index + "/_bulk?refresh=wait_for",
                body.toString(), "application/x-ndjson"));
        for (JsonNode item : bulk.path("items")) {
            int status = item.path("index").path("status").asInt();
            if (status >= 300 && status != 409) {
                throw new Unavailable(status);
            }
        }
        if (bulk.path("items").size() != documents.size()) {
            throw new Unavailable(503);
        }
    }

    private JsonNode request(String method, String path, Object body) {
        return read(exchange(method, path, body == null ? null : json.writeValueAsString(body), "application/json"));
    }

    private JsonNode read(HttpResponse<String> response) {
        if (response.statusCode() / 100 != 2) {
            throw new Unavailable(response.statusCode());
        }
        return json.readTree(response.body());
    }

    private HttpResponse<String> exchange(String method, String path, String body, String contentType) {
        var builder = HttpRequest.newBuilder(endpoint.resolve(path)).timeout(Duration.ofSeconds(4))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            builder.header("Content-Type", contentType);
        }
        if (!apiKey.isBlank()) {
            builder.header("Authorization", "ApiKey " + apiKey);
        }
        try {
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new Unavailable(503);
        } catch (IOException exception) {
            throw new Unavailable(503);
        }
    }

    record Document(String id, long revision, FilmResponse film) {}

    static final class Unavailable extends RuntimeException {
        private final int status;

        Unavailable(int status) {
            super("Elasticsearch HTTP status " + status);
            this.status = status;
        }

        int status() {
            return status;
        }
    }
}
