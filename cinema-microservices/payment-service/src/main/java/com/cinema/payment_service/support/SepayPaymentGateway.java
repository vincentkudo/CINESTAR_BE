package com.cinema.payment_service.support;

import com.cinema.exception.BusinessException;
import com.cinema.exception.ErrorCode;
import com.cinema.payment_service.dto.request.SepayIncomingTransferRequest;
import com.cinema.payment_service.dto.response.CheckoutResponse;
import com.cinema.payment_service.dto.response.RefundResponse;
import com.cinema.payment_service.entity.PaymentTransaction;
import com.cinema.payment_service.grpc.BookingGrpcClient.BookingPaymentContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
public class SepayPaymentGateway implements RefundablePaymentGateway {
    public static final String METHOD = "SEPAY";
    private static final ObjectMapper API_JSON = new ObjectMapper();
    private static final Pattern ORDER_CODE = Pattern.compile("CS[0-9A-F]{24}", Pattern.CASE_INSENSITIVE);
    private static final Pattern ORDER_CODE_IN_CONTENT = Pattern.compile(
            "(?<![A-Z0-9])" + ORDER_CODE.pattern() + "(?![A-Z0-9])", Pattern.CASE_INSENSITIVE);
    private static final DateTimeFormatter TRANSACTION_DATE =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT);
    private final String bank;
    private final String account;
    private final String apiKey;
    private final RestClient queryClient;
    private final UUID accountId;
    private final boolean refundsEnabled;

    public SepayPaymentGateway(@Value("${sepay.bank}") String bank,
            @Value("${sepay.account}") String account, @Value("${sepay.webhook-api-key}") String apiKey,
            @Value("${sepay.api-token}") String token, @Value("${sepay.bank-account-id}") String accountId,
            @Value("${sepay.sandbox}") boolean sandbox,
            @Value("${sepay.refunds-enabled}") boolean refundsEnabled) {
        this.bank = bank;
        this.account = account;
        this.apiKey = apiKey;
        this.accountId = accountId.isBlank() ? null : UUID.fromString(accountId);
        this.refundsEnabled = refundsEnabled;
        var factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build());
        factory.setReadTimeout(Duration.ofSeconds(6));
        this.queryClient = token.isBlank() || this.accountId == null ? null : RestClient.builder()
                .baseUrl(sandbox ? "https://userapi-sandbox.sepay.vn/v2" : "https://userapi.sepay.vn/v2")
                .requestFactory(factory)
                .defaultHeaders(headers -> headers.setBearerAuth(token))
                .build();
    }

    public boolean isConfigured() {
        return !bank.isBlank() && !account.isBlank() && !apiKey.isBlank();
    }

    public boolean canReconcile() {
        return queryClient != null;
    }

    public boolean canRefund() {
        return canReconcile() && refundsEnabled;
    }

    @Override
    public String paymentMethod() {
        return METHOD;
    }

    @Override
    public String createOrderReference(UUID bookingId, UUID idempotencyKey) {
        return orderCode(bookingId, idempotencyKey);
    }

    @Override
    public void validateCheckoutAmount(BigDecimal amount) {
        if (amount.signum() <= 0 || amount.stripTrailingZeros().scale() > 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }
    }

    @Override
    public void validateConfiguration() {
        if (!isConfigured()) {
            throw new IllegalStateException("SePay bank, account and webhook API key are required");
        }
    }

    @Override
    public CheckoutResponse openCheckout(PaymentTransaction transaction, BookingPaymentContext booking, String clientIp) {
        validateConfiguration();
        String qrUrl = qrUrl(transaction);
        return CheckoutResponse.builder()
                .payUrl(qrUrl)
                .responsePayloadJson(JsonNodeFactory.instance.objectNode().put("qrCodeUrl", qrUrl).toString())
                .build();
    }

    public boolean accepts(String authorization) {
        return isConfigured() && authorization != null && MessageDigest.isEqual(
                ("Apikey " + apiKey).getBytes(StandardCharsets.UTF_8),
                authorization.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public RefundResponse refund(PaymentTransaction transaction, BigDecimal amount, String reason, String clientIp) {
        if (!canRefund() || transaction.getSepayTransactionId() == null
                || !METHOD.equals(transaction.getPaymentMethod()) || amount == null
                || amount.signum() <= 0 || amount.compareTo(transaction.getAmount()) > 0) {
            throw new IllegalArgumentException("Invalid SePay refund request");
        }
        return refundResponse(submitRefund(transaction.getSepayTransactionId(), transaction.getId(), amount), amount);
    }

    public RefundResponse queryRefundStatus(String refundId, BigDecimal amount) {
        return refundResponse(queryRefund(refundId, amount), amount);
    }

    private RefundResponse refundResponse(Refund refund, BigDecimal amount) {
        var outcome = switch (refund.status()) {
            case PENDING -> RefundResponse.Outcome.PENDING;
            case SUCCEEDED -> RefundResponse.Outcome.COMPLETED;
            case FAILED, REJECTED -> RefundResponse.Outcome.FAILED;
        };
        return RefundResponse.builder().providerTransactionNumber(refund.id())
                .transactionStatus(refund.status().name()).amount(amount).outcome(outcome).build();
    }

    public Optional<GatewayPaymentNotification> decodeIncomingTransfer(SepayIncomingTransferRequest transfer) {
        String recipient = transfer.subAccount() == null || transfer.subAccount().isBlank()
                ? transfer.accountNumber() : transfer.subAccount();
        if (!"in".equals(transfer.transferType()) || !account.equals(recipient)) {
            return Optional.empty();
        }
        String orderCode = resolveOrderCode(transfer.code(), transfer.content());
        if (orderCode == null) {
            return Optional.empty();
        }
        if (transfer.id() == null || transfer.id() <= 0
                || transfer.transferAmount() == null || transfer.transferAmount().signum() <= 0
                || transfer.transactionDate() == null
                || (transfer.referenceCode() != null && transfer.referenceCode().length() > 120)) {
            throw new IllegalArgumentException("Invalid SePay transaction details");
        }

        LocalDateTime paidAt = LocalDateTime.parse(transfer.transactionDate(), TRANSACTION_DATE);
        String providerRef = transfer.id().toString();
        String bankReference = transfer.referenceCode() == null || transfer.referenceCode().isBlank()
                ? null : transfer.referenceCode();
        return Optional.of(new GatewayPaymentNotification(METHOD, orderCode.toUpperCase(Locale.ROOT),
                providerRef, "SEPAY:" + providerRef, transfer.transferAmount(), paidAt, true, null, bankReference));
    }

    private static String resolveOrderCode(String reportedCode, String content) {
        if (reportedCode != null && !reportedCode.isBlank()) {
            return ORDER_CODE.matcher(reportedCode).matches() ? reportedCode : null;
        }
        if (content == null) {
            return null;
        }
        var matches = ORDER_CODE_IN_CONTENT.matcher(content);
        if (!matches.find()) {
            return null;
        }
        String code = matches.group();
        return matches.find() ? null : code;
    }
    public static String orderCode(UUID bookingId, UUID attemptId) {
        String seed = bookingId + ":" + (attemptId == null ? UUID.randomUUID() : attemptId);
        String suffix = UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8))
                .toString().replace("-", "").substring(0, 24);
        return "CS" + suffix.toUpperCase(Locale.ROOT);
    }

    private String qrUrl(PaymentTransaction transaction) {
        return UriComponentsBuilder.fromUriString("https://vietqr.app/img")
                .queryParam("acc", "{account}")
                .queryParam("bank", "{bank}")
                .queryParam("amount", "{amount}")
                .queryParam("des", "{code}")
                .encode()
                .buildAndExpand(account, bank, transaction.getAmount().toBigIntegerExact(),
                        transaction.getOrderInvoiceNumber())
                .toUriString();
    }

    public List<Transfer> findIncomingTransfers(PaymentTransaction payment) {
        String code = payment.getOrderInvoiceNumber();
        String reference = payment.getSepayBankReference();
        String response = queryClient.get().uri(builder -> {
            builder.path("/transactions")
                    .queryParam("bank_account_id", accountId)
                    .queryParam("transfer_type", "in")
                    .queryParam("q", code)
                    .queryParam("per_page", 100);
            if (reference != null) {
                builder.queryParam("reference_number", "{reference}");
                return builder.build(Map.of("reference", reference));
            }
            return builder.build();
        }).retrieve().body(String.class);
        JsonNode envelope = parseApiResponse(response);
        JsonNode data = successData(envelope);
        if (!data.isArray() || envelope.path("meta").path("pagination").path("has_more").asBoolean()) {
            throw new IllegalStateException("Incomplete SePay transaction lookup");
        }

        List<Transfer> matches = new ArrayList<>();
        for (JsonNode row : data) {
            String bankRef = row.path("reference_number").asText(null);
            String rowCode = resolveOrderCode(row.path("code").asText(null),
                    row.path("transaction_content").asText(null));
            if (!code.equalsIgnoreCase(rowCode)
                    || !accountId.toString().equalsIgnoreCase(row.path("bank_account_id").asText())
                    || !"in".equals(row.path("transfer_type").asText())
                    || reference != null && !reference.equals(bankRef)) {
                continue;
            }
            JsonNode amount = row.path("amount_in");
            if (amount.isIntegralNumber() && amount.bigIntegerValue().signum() > 0) {
                matches.add(new Transfer(UUID.fromString(row.path("id").asText()), bankRef,
                        amount.decimalValue(), LocalDateTime.parse(row.path("transaction_date").asText(), TRANSACTION_DATE)));
            }
        }
        return matches;
    }

    private Refund submitRefund(UUID originalTransactionId, UUID paymentId, BigDecimal amount) {
        String response = queryClient.post().uri("/transactions/{id}/refund", originalTransactionId)
                .header("X-Idempotency-Key", "cinemastar-refund-" + paymentId)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("refund_amount", amount.toBigIntegerExact()))
                .retrieve().body(String.class);
        return readRefund(parseApiResponse(response), amount);
    }

    private Refund queryRefund(String refundId, BigDecimal amount) {
        String response = queryClient.get().uri("/bank-accounts/{account}/refunds/{refund}", accountId, refundId)
                .retrieve().body(String.class);
        Refund result = readRefund(parseApiResponse(response), amount);
        if (!refundId.equals(result.id())) {
            throw new IllegalStateException("SePay returned a different refund ID");
        }
        return result;
    }

    private static Refund readRefund(JsonNode envelope, BigDecimal amount) {
        JsonNode data = successData(envelope);
        String id = data.path("refund_id").asText();
        if (id.isBlank() || !data.path("amount").isIntegralNumber()
                || amount.compareTo(data.path("amount").decimalValue()) != 0
                || !"VND".equals(data.path("currency").asText())) {
            throw new IllegalStateException("Invalid SePay refund response");
        }
        return new Refund(id, RefundStatus.valueOf(data.path("status").asText().toUpperCase(Locale.ROOT)));
    }

    private static JsonNode successData(JsonNode envelope) {
        if (envelope == null || !"success".equals(envelope.path("status").asText()) || !envelope.hasNonNull("data")) {
            throw new IllegalStateException("Invalid SePay API response");
        }
        return envelope.get("data");
    }

    private static JsonNode parseApiResponse(String response) {
        if (response == null || response.isBlank()) {
            throw new IllegalStateException("Empty SePay API response");
        }
        try {
            return API_JSON.readTree(response);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Invalid SePay API JSON", exception);
        }
    }

    public record Transfer(UUID id, String reference, BigDecimal amount, LocalDateTime paidAt) {}

    private record Refund(String id, RefundStatus status) {}

    private enum RefundStatus { PENDING, SUCCEEDED, FAILED, REJECTED }
}
