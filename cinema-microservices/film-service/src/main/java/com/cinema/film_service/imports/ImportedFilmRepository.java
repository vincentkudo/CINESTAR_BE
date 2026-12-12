package com.cinema.film_service.imports;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

interface ImportedFilmRepository extends JpaRepository<ImportedFilm, UUID> {
    @Query("select draft.sourceUrl from ImportedFilm draft")
    List<String> findSourceUrls();

    List<ImportedFilm> findByTitleKey(String titleKey);

    Page<ImportedFilm> findByReviewedAtIsNull(Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<ImportedFilm> findByIdAndReviewedAtIsNull(UUID id);
}
