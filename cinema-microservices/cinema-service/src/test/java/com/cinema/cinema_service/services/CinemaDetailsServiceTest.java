package com.cinema.cinema_service.services;

import com.cinema.cinema_service.dto.response.CinemaResponse;
import com.cinema.cinema_service.dto.response.CinemaStaffSummary;
import com.cinema.cinema_service.grpc.UserGrpcClient;
import com.cinema.exception.BusinessException;
import com.cinema.exception.ErrorCode;
import com.cinema.http.HeaderNames;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CinemaDetailsServiceTest {
    private final CinemaService cinemaService = mock(CinemaService.class);
    private final UserGrpcClient directory = mock(UserGrpcClient.class);
    private final CinemaDetailsService service = new CinemaDetailsService(cinemaService, directory);
    private final UUID cinemaId = UUID.randomUUID();
    private final UUID managerId = UUID.randomUUID();
    private final UUID staffId = UUID.randomUUID();

    @Test
    void managerReceivesAssignedStaffFromOneDirectoryCall() {
        var staff = new CinemaStaffSummary(staffId, "Nhân viên", "xxxxxxx01234");
        when(cinemaService.getCinemaById(cinemaId)).thenReturn(cinema());
        when(directory.getUserDirectory(Set.of(managerId, staffId))).thenReturn(Map.of(
                managerId, new CinemaStaffSummary(managerId, "Quản lý", null), staffId, staff));

        CinemaResponse response = service.getCinemaDetails(cinemaId, request(HeaderNames.ROLE_MANAGER));

        assertThat(response.getManagerName()).isEqualTo("Quản lý");
        assertThat(response.getStaffs()).containsExactly(staff);
        verify(directory).getUserDirectory(Set.of(managerId, staffId));
    }

    @Test
    void staffCannotReadTheDirectoryOfOtherEmployees() {
        when(cinemaService.getCinemaById(cinemaId)).thenReturn(cinema());
        when(directory.getUserDirectory(Set.of(managerId))).thenReturn(Map.of(
                managerId, new CinemaStaffSummary(managerId, "Quản lý", null)));

        CinemaResponse response = service.getCinemaDetails(cinemaId, request(HeaderNames.ROLE_STAFF));

        assertThat(response.getManagerName()).isEqualTo("Quản lý");
        assertThat(response.getStaffs()).isEmpty();
        verify(directory).getUserDirectory(Set.of(managerId));
    }

    @Test
    void unauthorizedCinemaNeverReachesTheDirectory() {
        when(cinemaService.getCinemaById(cinemaId)).thenThrow(new BusinessException(ErrorCode.FORBIDDEN));
        assertThrows(BusinessException.class,
                () -> service.getCinemaDetails(cinemaId, request(HeaderNames.ROLE_MANAGER)));
        verifyNoInteractions(directory);
    }

    private CinemaResponse cinema() {
        return CinemaResponse.builder().id(cinemaId).managerId(managerId).staffIds(List.of(staffId)).build();
    }

    private MockHttpServletRequest request(String role) {
        var request = new MockHttpServletRequest();
        request.addHeader(HeaderNames.X_USER_ROLE, role);
        return request;
    }
}
