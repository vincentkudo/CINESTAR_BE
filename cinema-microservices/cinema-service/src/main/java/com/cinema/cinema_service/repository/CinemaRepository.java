package com.cinema.cinema_service.repository;

import com.cinema.cinema_service.entity.Cinema;
import com.cinema.cinema_service.enums.CinemaStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CinemaRepository extends JpaRepository<Cinema, UUID> {

    Optional<Cinema> findByIdAndIsDeletedFalse(UUID id);

    List<Cinema> findAllByManagerIdAndIsDeletedFalseOrderByCreatedAtDesc(UUID managerId);

    List<Cinema> findAllByIsDeletedFalseOrderByCreatedAtDesc();

    @Query("select c.id from Cinema c where c.managerId = :managerId and c.isDeleted = false order by c.createdAt desc")
    List<UUID> findManagedCinemaIds(@Param("managerId") UUID managerId);

    @Query("""
            select c.id from Cinema c
            where c.isDeleted = false and c.status = :status
              and exists (
                  select s.id from CinemaStaff s
                  where s.cinemaId = c.id and s.staffId = :staffId and s.active = true
              )
            """)
    List<UUID> findAssignedCinemaIds(@Param("staffId") UUID staffId, @Param("status") CinemaStatus status);

    boolean existsByCodeIgnoreCaseAndIsDeletedFalse(String code);

    boolean existsByCodeIgnoreCaseAndIdNotAndIsDeletedFalse(String code, UUID id);
}
