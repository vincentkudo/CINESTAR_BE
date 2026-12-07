package com.cinema.cinema_service.services;

import com.cinema.cinema_service.dto.response.CinemaResponse;
import com.cinema.cinema_service.dto.response.CinemaStaffSummary;
import com.cinema.cinema_service.grpc.UserGrpcClient;
import com.cinema.exception.BusinessException;
import com.cinema.http.HeaderNames;
import com.cinema.http.RequestAuthUtils;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class CinemaDetailsService {
    private final CinemaService cinemaService;
    private final UserGrpcClient userGrpcClient;

    public CinemaResponse getCinemaDetails(UUID cinemaId, HttpServletRequest request) {
        // The database transaction closes before the directory RPC.
        CinemaResponse cinema = cinemaService.getCinemaById(cinemaId);
        String role = RequestAuthUtils.requireRoleHeader(request);
        boolean canViewStaff = HeaderNames.ROLE_ADMIN.equals(role) || HeaderNames.ROLE_MANAGER.equals(role);
        List<UUID> staffIds = canViewStaff ? cinema.getStaffIds() : List.of();
        Set<UUID> userIds = new LinkedHashSet<>(staffIds);
        UUID managerId = cinema.getManagerId();
        if (managerId != null) {
            userIds.add(managerId);
        }
        cinema.setStaffs(List.of());
        if (userIds.isEmpty()) {
            return cinema;
        }

        try {
            Map<UUID, CinemaStaffSummary> users = userGrpcClient.getUserDirectory(userIds);
            CinemaStaffSummary manager = managerId == null ? null : users.get(managerId);
            if (manager != null) {
                cinema.setManagerName(manager.name());
            }
            cinema.setStaffs(staffIds.stream().map(users::get).filter(Objects::nonNull).toList());
        } catch (BusinessException ex) {
            log.warn("Could not resolve personnel for cinemaId={}, errorKey={}", cinemaId, ex.getErrorCode().name());
        }
        return cinema;
    }
}
