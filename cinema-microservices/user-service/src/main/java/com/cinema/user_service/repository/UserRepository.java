package com.cinema.user_service.repository;

import com.cinema.Enum.UserEnum;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import com.cinema.user_service.entity.User;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface UserRepository extends JpaRepository<User, UUID>, UserSearchRepository {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :id and u.isDeleted = false")
    Optional<User> findLockedByIdAndIsDeletedFalse(UUID id);

    boolean existsByEmail(String email);

    boolean existsByPhone(String phone);

    Page<User> findByRoleAndIsDeletedFalse(UserEnum.UserRole role, Pageable pageable);

    Optional<User> findByPhoneAndRoleAndIsDeletedFalse(String phone, UserEnum.UserRole role);

    Optional<User> findByIdAndRoleAndIsDeletedFalse(UUID id, UserEnum.UserRole role);

    Optional<User> findByIdAndRoleAndIsDeletedTrue(UUID id, UserEnum.UserRole role);

    @Transactional(readOnly = true)
    Optional<User> findByIdAndIsDeletedFalse(UUID id);

    @Query("""
            select u.id as id, u.name as name, u.role as role, u.cccdLastFive as cccdLastFive
            from User u where u.id in :ids and u.isDeleted = false
            """)
    List<DirectoryProjection> findDirectoryByIds(@Param("ids") Collection<UUID> ids);

    interface DirectoryProjection {
        UUID getId();
        String getName();
        UserEnum.UserRole getRole();
        String getCccdLastFive();
    }

    boolean existsByIdAndIsDeletedFalse(UUID id);

    @Modifying
    @Query("""
            update User u
               set u.loyaltyPoints = :loyaltyPoints,
                   u.timeUpdated = :timeUpdated
             where u.id = :userId
               and u.isDeleted = false
            """)
    int updateLoyaltyPoints(
            @Param("userId") UUID userId,
            @Param("loyaltyPoints") Long loyaltyPoints,
            @Param("timeUpdated") LocalDateTime timeUpdated);

    @Modifying
    @Query("""
            update User u
               set u.lifetimePaidAmount = :lifetimePaidAmount,
                   u.timeUpdated = :timeUpdated
             where u.id = :userId
               and u.isDeleted = false
            """)
    int updateLifetimePaidAmount(
            @Param("userId") UUID userId,
            @Param("lifetimePaidAmount") BigDecimal lifetimePaidAmount,
            @Param("timeUpdated") LocalDateTime timeUpdated);
}
