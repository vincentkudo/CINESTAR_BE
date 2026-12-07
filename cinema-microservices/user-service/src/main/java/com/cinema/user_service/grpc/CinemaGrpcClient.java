package com.cinema.user_service.grpc;

import com.cinema.exception.BusinessException;
import com.cinema.exception.ErrorCode;
import com.cinema.grpc.cinema.CinemaInternalServiceGrpc;
import com.cinema.grpc.cinema.GetCinemaIdsByUserIdReply;
import com.cinema.grpc.cinema.GetCinemaByUserIdRequest;
import io.grpc.StatusRuntimeException;
import org.springframework.grpc.client.GrpcChannelFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Component
public class CinemaGrpcClient {

    private final CinemaInternalServiceGrpc.CinemaInternalServiceBlockingStub cinemaBlockingStub;

    public CinemaGrpcClient(GrpcChannelFactory channelFactory) {
        this.cinemaBlockingStub = CinemaInternalServiceGrpc.newBlockingStub(channelFactory.createChannel("cinema"));
    }

    public List<UUID> getCinemaIdsByUserId(UUID userId, String role) {
        try {
            GetCinemaIdsByUserIdReply reply = cinemaBlockingStub.withDeadlineAfter(3, TimeUnit.SECONDS).getCinemaIdsByUserId(
                    GetCinemaByUserIdRequest.newBuilder()
                            .setUserId(userId.toString())
                            .setRole(role == null ? "" : role)
                            .build());

            if (!reply.getSuccess()) {
                throw new BusinessException(ErrorCode.CINEMA_SERVICE_ERROR);
            }

            return reply.getCinemaIdsList().stream().map(UUID::fromString).toList();
        } catch (StatusRuntimeException | IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.CINEMA_SERVICE_ERROR);
        }
    }
}
