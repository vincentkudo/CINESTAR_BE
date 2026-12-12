package com.cinema.film_service.imports;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "film_import_drafts")
@JsonIgnoreProperties({"titleKey", "reviewedAt"})
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ImportedFilm {
    @Id
    @GeneratedValue
    private UUID id;
    private String source;
    @Column(nullable = false, unique = true, length = 512)
    private String sourceUrl;
    @Column(nullable = false)
    private String titleKey;
    private String title;
    private String director;
    @Column(columnDefinition = "text")
    private String actors;
    private String genres;
    private String duration;
    private String country;
    private String language;
    private String ageRating;
    private String releaseDate;
    @Column(columnDefinition = "text")
    private String description;
    @Column(columnDefinition = "text")
    private String posterUrl;
    @Column(columnDefinition = "text")
    private String trailerUrl;
    private Instant importedAt;
    private Boolean possibleDuplicate;
    private Instant reviewedAt;

    void markPossibleDuplicate() {
        possibleDuplicate = true;
    }

    void markReviewed() {
        reviewedAt = Instant.now();
    }

    ImportedFilm(String source, String sourceUrl, String titleKey, String title, String director, String actors,
                 String genres, String duration, String country, String language, String ageRating,
                 String releaseDate, String description, String posterUrl, String trailerUrl) {
        this.source = source;
        this.sourceUrl = sourceUrl;
        this.titleKey = titleKey;
        this.title = title;
        this.director = director;
        this.actors = actors;
        this.genres = genres;
        this.duration = duration;
        this.country = country;
        this.language = language;
        this.ageRating = ageRating;
        this.releaseDate = releaseDate;
        this.description = description;
        this.posterUrl = posterUrl;
        this.trailerUrl = trailerUrl;
        this.importedAt = Instant.now();
    }
}
