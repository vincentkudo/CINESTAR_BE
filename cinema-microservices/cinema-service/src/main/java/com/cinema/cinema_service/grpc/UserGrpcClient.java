package com.cinema.cinema_service.grpc;

import com.cinema.cinema_service.dto.response.CinemaStaffSummary;
import com.cinema.exception.BusinessException;
import com.cinema.exception.ErrorCode;
import com.cinema.grpc.GrpcErrorUtils;
import com.cinema.grpc.user.GetUserBasicByIdReply;
import com.cinema.grpc.user.GetUserBasicByIdRequest;
import com.cinema.grpc.user.GetUserDirectoryRequest;
import com.cinema.grpc.user.UserInternalServiceGrpc;
import io.grpc.StatusRuntimeException;
import org.springframework.grpc.client.GrpcChannelFactory;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.Collection;
import java.util.Map;
import java.util.HashMap;
import java.util.concurrent.TimeUnit;

@Component
public class UserGrpcClient {

    private final UserInternalServiceGrpc.UserInternalServiceBlockingStub userBlockingStub;

    public UserGrpcClient(GrpcChannelFactory channelFactory) {
        this.userBlockingStub = UserInternalServiceGrpc.newBlockingStub(channelFactory.createChannel("user"));
    }

    public String getUserNameById(UUID userId) {
        try {
            GetUserBasicByIdReply reply = userBlockingStub.getUserBasicById(
                    GetUserBasicByIdRequest.newBuilder()
                            .setUserId(userId.toString())
                            .build());

            if (!reply.getSuccess()) {
                throw new BusinessException(GrpcErrorUtils.resolve(reply.getErrorKey(), ErrorCode.USER_NOT_FOUND));
            }

            if (!reply.hasUser()) {
                throw new BusinessException(ErrorCode.USER_NOT_FOUND);
            }

            String name = reply.getUser().getName();
            return (name == null || name.isBlank()) ? null : name;
        } catch (StatusRuntimeException ex) {
            throw new BusinessException(ErrorCode.EXTERNAL_SERVICE_ERROR);
        }
    }

    public Map<UUID, CinemaStaffSummary> getUserDirectory(Collection<UUID> ids) {
        try {
            var reply = userBlockingStub.withDeadlineAfter(3, TimeUnit.SECONDS)
                    .getUserDirectory(GetUserDirectoryRequest.newBuilder()
                            .addAllUserIds(ids.stream().map(UUID::toString).toList())
                            .build());
            if (!reply.getSuccess()) {
                throw new BusinessException(GrpcErrorUtils.resolve(reply.getErrorKey(), ErrorCode.EXTERNAL_SERVICE_ERROR));
            }
            Map<UUID, CinemaStaffSummary> users = new HashMap<>();
            for (var entry : reply.getUsersList()) {
                UUID id = UUID.fromString(entry.getId());
                users.put(id, new CinemaStaffSummary(id, entry.getName(),
                        entry.getMaskedCccd().isBlank() ? null : entry.getMaskedCccd()));
            }
            return users;
        } catch (StatusRuntimeException | IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.EXTERNAL_SERVICE_ERROR);
        }
    }
}
