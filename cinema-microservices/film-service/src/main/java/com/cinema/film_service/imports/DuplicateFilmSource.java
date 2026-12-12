package com.cinema.film_service.imports;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "film_import_duplicate_sources")
class DuplicateFilmSource {
    @Id
    @Column(length = 512)
    private String sourceUrl;

    protected DuplicateFilmSource() {}

    DuplicateFilmSource(String sourceUrl) {
        this.sourceUrl = sourceUrl;
    }
}
