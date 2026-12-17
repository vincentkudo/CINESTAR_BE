package com.cinema.identity_service.entity;

import com.cinema.identity_service.dto.request.ForgotPasswordRequest;
import com.cinema.identity_service.dto.request.RegisterCustomerRequest;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.*;

import java.time.LocalDateTime;

// ignoreUnknown: OTP values written before verifyAttempts was removed still deserialize.
@JsonIgnoreProperties(ignoreUnknown = true)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class OtpData {

    private String verifyToken;
    private String subject;
    private String otpHash;
    private OtpPurpose purpose;

    private LocalDateTime expiredAt;
    private LocalDateTime lastSentAt;
    private RegisterCustomerRequest registerCustomerRequest;
    private ForgotPasswordRequest forgotPasswordRequest;
    @Builder.Default
    private int sendCount = 1;

    // Verify attempts are counted in a separate Redis key with INCR (atomic),
    // not here: incrementing a field of this JSON value needs read-modify-write,
    // which lets concurrent requests bypass the limit.

    public enum OtpPurpose {
        REGISTER,
        FORGOT_PASSWORD
    }
}
