package com.cinema.payment_service.support;

import com.cinema.payment_service.entity.PaymentTransaction;
import com.cinema.payment_service.grpc.BookingGrpcClient.BookingPaymentContext;
import com.cinema.payment_service.vnpay.VnpayReconciliation;
import com.cinema.payment_service.vnpay.VnpayReconciliationRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Component
public class VnpayPaymentGateway implements PaymentGateway {
    private static final DateTimeFormatter VNPAY_TIME = DateTimeFormatter
            .ofPattern("yyyyMMddHHmmss").withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

    private final URI payUrl;
    private final String terminal;
    private final String secret;
    private final URI returnUrl;
    private final RestClient queryClient = RestClient.builder().requestFactory(queryRequestFactory()).build();
    @Value("${vnpay.query-url}")
    private URI queryUrl;
    private final VnpayReconciliationRepository reconciliation;

    public void scheduleReconciliation(PaymentTransaction transaction) {
        reconciliation.save(new VnpayReconciliation(transaction));
    }

    private static JdkClientHttpRequestFactory queryRequestFactory() {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(Duration.ofSeconds(5));
        return factory;
    }

    public VnpayPaymentGateway(@Value("${vnpay.pay-url}") URI payUrl,
            @Value("${vnpay.tmn-code}") String terminal,
            @Value("${vnpay.hash-secret}") String secret,
            @Value("${vnpay.return-url}") URI returnUrl, VnpayReconciliationRepository reconciliation) {
        this.payUrl = payUrl;
        this.terminal = terminal;
        this.secret = secret;
        this.returnUrl = returnUrl;
        this.reconciliation = reconciliation;
    }

    @Override
    public void validateConfiguration() {
        if (terminal.isBlank() || secret.isBlank()) {
            throw new IllegalStateException("VNPAY terminal and signing secret are required");
        }
    }

    @Override
    public String paymentMethod() {
        return "VNPAY";
    }

    @Override
    public Checkout openCheckout(PaymentTransaction transaction, BookingPaymentContext booking, String clientIp) {
        URI link = createCheckout(transaction.getOrderInvoiceNumber(), transaction.getAmount().longValueExact(),
                clientIp, returnToBooking(transaction.getBookingId()), Instant.now(),
                transaction.getExpiresAt().atZone(VNPAY_TIME.getZone()).toInstant());
        return new Checkout(link.toString(), null, null);
    }

    public URI returnToBooking(UUID bookingId) {
        return UriComponentsBuilder.fromUri(returnUrl)
                .queryParam("bookingId", bookingId).build().toUri();
    }

    public URI createCheckout(String reference, long amountVnd, String clientIp,
            URI returnUrl, Instant createdAt, Instant expiresAt) {
        validateConfiguration();
        if (amountVnd <= 0 || !expiresAt.isAfter(createdAt)) {
            throw new IllegalArgumentException("Invalid amount or payment expiration");
        }
        String query = VnpaySignature.canonicalQuery(Map.ofEntries(
                Map.entry("vnp_Version", "2.1.0"),
                Map.entry("vnp_Command", "pay"),
                Map.entry("vnp_TmnCode", terminal),
                Map.entry("vnp_Amount", Long.toString(Math.multiplyExact(amountVnd, 100))),
                Map.entry("vnp_CurrCode", "VND"),
                Map.entry("vnp_TxnRef", reference),
                Map.entry("vnp_OrderInfo", "CinemaStar " + reference),
                Map.entry("vnp_OrderType", "other"),
                Map.entry("vnp_Locale", "vn"),
                Map.entry("vnp_IpAddr", clientIp),
                Map.entry("vnp_ReturnUrl", returnUrl.toASCIIString()),
                Map.entry("vnp_CreateDate", VNPAY_TIME.format(createdAt)),
                Map.entry("vnp_ExpireDate", VNPAY_TIME.format(expiresAt))));
        return URI.create(payUrl + "?" + query + "&vnp_SecureHash=" + VnpaySignature.sign(query, secret));
    }

    public boolean verifyNotification(Map<String, String> fields) {
        return !terminal.isBlank() && !secret.isBlank() && terminal.equals(fields.get("vnp_TmnCode"))
                && VnpaySignature.verify(fields, secret);
    }

    public enum QueryState {
        PAID, FAILED, REVERSED, UNKNOWN
    }

    public record QueryResult(QueryState state, GatewayPaymentNotification notification) {
    }

    public QueryResult queryCheckout(String reference, String checkoutUrl) {
        validateConfiguration();
        var checkout = UriComponentsBuilder.fromUriString(checkoutUrl)
                .build().getQueryParams();
        String openedAt = checkout.getFirst("vnp_CreateDate");
        if (openedAt == null || !openedAt.matches("[0-9]{14}")) {
            return new QueryResult(QueryState.UNKNOWN, null);
        }
        Map<String, String> request = new LinkedHashMap<>();
        request.put("vnp_RequestId", UUID.randomUUID().toString().replace("-", ""));
        request.put("vnp_Version", "2.1.0");
        request.put("vnp_Command", "querydr");
        request.put("vnp_TmnCode", terminal);
        request.put("vnp_TxnRef", reference);
        request.put("vnp_TransactionDate", openedAt);
        request.put("vnp_CreateDate", VNPAY_TIME.format(Instant.now()));
        request.put("vnp_IpAddr", "127.0.0.1");
        request.put("vnp_OrderInfo", "CinemaStar " + reference);
        request.put("vnp_SecureHash", VnpaySignature.sign(String.join("|", request.values()), secret));
        Map<String, String> response = queryClient.post().uri(queryUrl)
                .contentType(MediaType.APPLICATION_JSON).body(request).retrieve()
                .body(new ParameterizedTypeReference<Map<String, String>>() {
                });
        return interpretQueryResponse(reference, response);
    }

    QueryResult interpretQueryResponse(String reference, Map<String, String> response) {
        if (response == null || !"00".equals(response.get("vnp_ResponseCode"))
                || !"querydr".equals(response.get("vnp_Command")) || !terminal.equals(response.get("vnp_TmnCode"))
                || !reference.equals(response.get("vnp_TxnRef")) || !"01".equals(response.get("vnp_TransactionType"))) {
            return new QueryResult(QueryState.UNKNOWN, null);
        }
        String signed = Stream.of(
                "vnp_ResponseId", "vnp_Command", "vnp_ResponseCode", "vnp_Message", "vnp_TmnCode",
                "vnp_TxnRef", "vnp_Amount", "vnp_BankCode", "vnp_PayDate", "vnp_TransactionNo",
                "vnp_TransactionType", "vnp_TransactionStatus", "vnp_OrderInfo")
                .map(key -> Objects.toString(response.get(key), ""))
                .collect(Collectors.joining("|"));
        String hash = response.getOrDefault("vnp_SecureHash", "");
        String promotionCode = Objects.toString(response.get("vnp_PromotionCode"), "");
        String promotionAmount = Objects.toString(response.get("vnp_PromotionAmount"), "");
        if (!matchesQueryHash(signed + "|" + promotionCode + "|" + promotionAmount, hash)
                && (!promotionCode.isEmpty() || !promotionAmount.isEmpty() || !matchesQueryHash(signed, hash))) {
            return new QueryResult(QueryState.UNKNOWN, null);
        }
        return switch (Objects.toString(response.get("vnp_TransactionStatus"), "")) {
            case "00" -> new QueryResult(QueryState.PAID, decodeNotification(response));
            case "02" -> new QueryResult(QueryState.FAILED, decodeNotification(response));
            case "04" -> new QueryResult(QueryState.REVERSED, null);
            default -> new QueryResult(QueryState.UNKNOWN, null);
        };
    }

    private boolean matchesQueryHash(String signed, String hash) {
        return hash != null && hash.matches("[a-fA-F0-9]{128}")
                && MessageDigest.isEqual(VnpaySignature.sign(signed, secret).getBytes(StandardCharsets.US_ASCII),
                        hash.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
    }

    public GatewayPaymentNotification decodeNotification(Map<String, String> fields) {
        String reference = fields.getOrDefault("vnp_TxnRef", "");
        String amount = fields.getOrDefault("vnp_Amount", "");
        boolean paid = "00".equals(fields.get("vnp_ResponseCode")) && "00".equals(fields.get("vnp_TransactionStatus"));
        String providerRef = fields.getOrDefault("vnp_TransactionNo", "");
        if (reference.isBlank() || !amount.matches("[0-9]{1,12}")
                || (paid && !providerRef.matches("[0-9]{1,15}"))) {
            throw new IllegalArgumentException("Invalid payment details");
        }
        LocalDateTime paidAt = paid ? LocalDateTime.parse(fields.getOrDefault("vnp_PayDate", ""),
                DateTimeFormatter.ofPattern("uuuuMMddHHmmss").withResolverStyle(ResolverStyle.STRICT)) : null;
        String result = fields.getOrDefault("vnp_ResponseCode", "");
        String status = fields.getOrDefault("vnp_TransactionStatus", "");
        return new GatewayPaymentNotification(paymentMethod(), reference, providerRef,
                "VNPAY:" + reference + ":" + providerRef + ":" + result + ":" + status,
                new BigDecimal(amount).movePointLeft(2), paidAt, paid, "VNPAY_RESULT_" + result + "_" + status);
    }

    public Map<String, String> acknowledge(GatewayPaymentNotification.Outcome outcome) {
        return switch (outcome) {
            case RECORDED -> ack("00", "Confirm success");
            case ALREADY_PROCESSED -> ack("02", "Order already confirmed");
            case ORDER_NOT_FOUND -> ack("01", "Order not found");
            case AMOUNT_MISMATCH -> ack("04", "Invalid amount");
        };
    }

    public static Map<String, String> ack(String code, String message) {
        return Map.of("RspCode", code, "Message", message);
    }
}
