package com.cinema.film_service.imports;

import java.util.List;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;

interface DuplicateFilmSourceRepository extends CrudRepository<DuplicateFilmSource, String> {
    @Query("select item.sourceUrl from DuplicateFilmSource item")
    List<String> findSourceUrls();
}
