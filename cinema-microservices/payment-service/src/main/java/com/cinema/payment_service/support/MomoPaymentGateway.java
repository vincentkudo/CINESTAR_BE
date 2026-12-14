package com.cinema.payment_service.support;

import com.cinema.exception.BusinessException;
import com.cinema.exception.ErrorCode;
import com.cinema.payment_service.config.MomoGatewayProperties;
import com.cinema.payment_service.dto.momo.MomoCreatePaymentResponse;
import com.cinema.payment_service.dto.momo.MomoIpnRequest;
import com.cinema.payment_service.dto.response.CheckoutResponse;
import com.cinema.payment_service.entity.PaymentTransaction;
import com.cinema.payment_service.grpc.BookingGrpcClient.BookingPaymentContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
@RequiredArgsConstructor
@Slf4j
public class MomoPaymentGateway implements PaymentGateway {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final MomoGatewayProperties properties;
    private final ObjectMapper objectMapper;
    private HttpClient httpClient;

    @Override
    public String paymentMethod() { return "MOMO_QR"; }

    @Override
    public CheckoutResponse openCheckout(PaymentTransaction transaction, BookingPaymentContext booking, String clientIp) {
        MomoCheckoutResult result = createCheckout(transaction, booking);
        return CheckoutResponse.builder()
                .payUrl(result.payUrl())
                .requestPayloadJson(result.requestPayloadJson())
                .responsePayloadJson(result.responsePayloadJson())
                .build();
    }

    @PostConstruct
    void init() {
        httpClient = HttpClient.newBuilder()
                .connectTimeout(REQUEST_TIMEOUT)
                .build();
    }

    public MomoCheckoutResult createCheckout(PaymentTransaction transaction, BookingPaymentContext bookingContext) {
        if (transaction == null || bookingContext == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }
        properties.validate();

        Map<String, Object> requestFields = buildRequestFields(transaction, bookingContext);
        String orderId = asString(requestFields.get("orderId"));
        String requestId = asString(requestFields.get("requestId"));
        log.info(
                "MOMO_CREATE_GATEWAY_REQUEST orderId={} requestId={} amount={} requestType={} redirectUrl={} ipnUrl={} endpoint={}",
                orderId,
                requestId,
                asString(requestFields.get("amount")),
                asString(requestFields.get("requestType")),
                asString(requestFields.get("redirectUrl")),
                asString(requestFields.get("ipnUrl")),
                resolveCreateEndpoint());
        String signature = sign(requestFields);
        requestFields.put("signature", signature);

        String requestJson = writeJson(requestFields);
        String responseJson = invokeCreateApi(requestJson, orderId, requestId);
        MomoCreatePaymentResponse response = readJson(responseJson);
        log.info(
                "MOMO_CREATE_GATEWAY_RESPONSE orderId={} requestId={} resultCode={} message={} payUrl={} qrCodeUrl={}",
                orderId,
                requestId,
                response == null || response.resultCode() == null ? "" : response.resultCode(),
                response == null ? "" : safeLogText(response.message()),
                response == null ? "" : safeLogText(response.payUrl()),
                response == null ? "" : safeLogText(response.qrCodeUrl()));

        if (response == null || response.resultCode() == null || response.resultCode() != 0
                || !StringUtils.hasText(response.payUrl())) {
            log.warn(
                    "MOMO_CREATE_GATEWAY_RESPONSE_INVALID orderId={} requestId={} resultCode={} payUrlPresent={}",
                    orderId,
                    requestId,
                    response == null || response.resultCode() == null ? "" : response.resultCode(),
                    response != null && StringUtils.hasText(response.payUrl()));
            throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        }

        return new MomoCheckoutResult(response.payUrl(), response.qrCodeUrl(), requestJson, responseJson);
    }

    private Map<String, Object> buildRequestFields(PaymentTransaction transaction, BookingPaymentContext bookingContext) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("partnerCode", properties.getPartnerCode());
        fields.put("requestId", transaction.getOrderInvoiceNumber());
        fields.put("amount", normalizeAmount(transaction.getAmount()));
        fields.put("orderId", transaction.getOrderInvoiceNumber());
        fields.put("orderInfo", buildOrderInfo(transaction, bookingContext));
        fields.put("redirectUrl", properties.getRedirectUrl());
        fields.put("ipnUrl", properties.getIpnUrl());
        fields.put("extraData", "");
        fields.put("requestType", properties.getRequestType());
        fields.put("lang", properties.getLang());
        return fields;
    }

    private String buildOrderInfo(PaymentTransaction transaction, BookingPaymentContext bookingContext) {
        return "CinemaStar booking " + transaction.getBookingId() + " showtime " + bookingContext.showtimeId();
    }

    private Long normalizeAmount(BigDecimal amount) {
        if (amount == null) {
            return 0L;
        }
        return amount.setScale(0, java.math.RoundingMode.HALF_UP).longValue();
    }

    public boolean verifyNotification(MomoIpnRequest request) {
        if (request == null || request.signature() == null
                || !request.signature().matches("[0-9a-fA-F]{64}")
                || !StringUtils.hasText(properties.getAccessKey())
                || !StringUtils.hasText(properties.getSecretKey())) {
            return false;
        }
        String expected = hmacSha256Hex(buildMomoSignatureBase(request), properties.getSecretKey());
        return java.security.MessageDigest.isEqual(java.util.HexFormat.of().parseHex(expected),
                java.util.HexFormat.of().parseHex(request.signature()));
    }

    public GatewayPaymentNotification decodeNotification(MomoIpnRequest request) {
        String reference = request.orderId();
        String providerRef = request.transId() == null ? reference : request.transId().toString();
        String eventKey = asString(request.resultCode()) + "|" + reference.trim() + "|"
                + asString(request.requestId()).trim() + "|" + asString(request.transId());
        boolean paid = request.resultCode() != null && (request.resultCode() == 0 || request.resultCode() == 9000);
        var paidAt = request.responseTime() == null ? java.time.LocalDateTime.now()
                : java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(request.responseTime()),
                        java.time.ZoneId.systemDefault());
        return new GatewayPaymentNotification(paymentMethod(), reference, providerRef, eventKey,
                request.amount() == null ? null : BigDecimal.valueOf(request.amount()), paidAt, paid,
                "MOMO_RESULT_" + (request.resultCode() == null ? "UNKNOWN" : request.resultCode()));
    }

    private String buildMomoSignatureBase(MomoIpnRequest request) {
        // Thứ tự field phải khớp tuyệt đối với spec của MoMo.
        // Chỉ cần sai tên field, sai thứ tự hoặc sai giá trị trim là verify signature sẽ fail.
        StringBuilder signed = new StringBuilder();
        appendSignedField(signed, "accessKey", properties.getAccessKey());
        appendSignedField(signed, "amount", request.amount() == null ? "" : String.valueOf(request.amount()));
        appendSignedField(signed, "extraData", asString(request.extraData()).trim());
        appendSignedField(signed, "message", asString(request.message()).trim());
        appendSignedField(signed, "orderId", asString(request.orderId()).trim());
        appendSignedField(signed, "orderInfo", asString(request.orderInfo()).trim());
        appendSignedField(signed, "orderType", asString(request.orderType()).trim());
        appendSignedField(signed, "partnerCode", asString(request.partnerCode()).trim());
        appendSignedField(signed, "payType", asString(request.payType()).trim());
        appendSignedField(signed, "requestId", asString(request.requestId()).trim());
        appendSignedField(signed, "responseTime",
                request.responseTime() == null ? "" : String.valueOf(request.responseTime()));
        appendSignedField(signed, "resultCode",
                request.resultCode() == null ? "" : String.valueOf(request.resultCode()));
        appendSignedField(signed, "transId", request.transId() == null ? "" : String.valueOf(request.transId()));
        return signed.toString();
    }

    private String sign(Map<String, Object> fields) {
        StringBuilder signed = new StringBuilder();
        appendSignedField(signed, "accessKey", properties.getAccessKey());
        appendSignedField(signed, "amount", asString(fields.get("amount")));
        appendSignedField(signed, "extraData", asString(fields.get("extraData")));
        appendSignedField(signed, "ipnUrl", asString(fields.get("ipnUrl")));
        appendSignedField(signed, "orderId", asString(fields.get("orderId")));
        appendSignedField(signed, "orderInfo", asString(fields.get("orderInfo")));
        appendSignedField(signed, "partnerCode", asString(fields.get("partnerCode")));
        appendSignedField(signed, "redirectUrl", asString(fields.get("redirectUrl")));
        appendSignedField(signed, "requestId", asString(fields.get("requestId")));
        appendSignedField(signed, "requestType", asString(fields.get("requestType")));

        return hmacSha256Hex(signed.toString(), properties.getSecretKey());
    }

    private void appendSignedField(StringBuilder signed, String key, String value) {
        if (signed.length() > 0) {
            signed.append('&');
        }
        signed.append(key).append('=').append(value == null ? "" : value);
    }

    private String asString(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private String hmacSha256Hex(String value, String secretKey) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        }
    }

    private String invokeCreateApi(String requestJson, String orderId, String requestId) {
        String endpoint = resolveCreateEndpoint();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(requestJson, StandardCharsets.UTF_8))
                .build();

        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            log.info(
                    "MOMO_CREATE_GATEWAY_HTTP_RESPONSE orderId={} requestId={} statusCode={} responseBodyLength={}",
                    safeLogText(orderId),
                    safeLogText(requestId),
                    response.statusCode(),
                    response.body() == null ? 0 : response.body().length());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.warn(
                        "MOMO_CREATE_GATEWAY_HTTP_NON_2XX orderId={} requestId={} statusCode={}",
                        safeLogText(orderId),
                        safeLogText(requestId),
                        response.statusCode());
                throw new BusinessException(ErrorCode.INTERNAL_ERROR);
            }
            return response.body();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.error("MOMO_CREATE_GATEWAY_HTTP_INTERRUPTED orderId={} requestId={}", safeLogText(orderId),
                    safeLogText(requestId));
            throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        } catch (IOException ex) {
            log.error("MOMO_CREATE_GATEWAY_HTTP_IO_ERROR orderId={} requestId={} error={}",
                    safeLogText(orderId), safeLogText(requestId), ex.getMessage());
            throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        }
    }

    private String resolveCreateEndpoint() {
        return properties.getBaseUrl().replaceAll("/+$", "") + "/v2/gateway/api/create";
    }

    private String safeLogText(String raw) {
        if (!StringUtils.hasText(raw)) {
            return "";
        }
        String value = raw.trim();
        if (value.length() <= 512) {
            return value;
        }
        return value.substring(0, 512);
    }

    private MomoCreatePaymentResponse readJson(String json) {
        try {
            return objectMapper.readValue(json, MomoCreatePaymentResponse.class);
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        }
    }

    private String writeJson(Map<String, Object> fields) {
        try {
            return objectMapper.writeValueAsString(fields);
        } catch (JsonProcessingException ex) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        }
    }

    public record MomoCheckoutResult(String payUrl,
                                     String qrCodeUrl,
                                     String requestPayloadJson,
                                     String responsePayloadJson) {
    }
}
