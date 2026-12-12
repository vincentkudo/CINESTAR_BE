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

    @Query("""
            select draft from ImportedFilm draft
            where draft.reviewedAt is null
              and (:keyword = '' or locate(:keyword, lower(draft.title)) > 0)
              and (:source = '' or draft.source = :source)
            """)
    Page<ImportedFilm> searchPending(String keyword, String source, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<ImportedFilm> findByIdAndReviewedAtIsNull(UUID id);
}
