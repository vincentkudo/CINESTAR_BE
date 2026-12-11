package com.cinema.payment_service.support;

import com.cinema.payment_service.entity.PaymentTransaction;
import com.cinema.payment_service.grpc.BookingGrpcClient.BookingPaymentContext;
import java.net.URI;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.ResolverStyle;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class VnpayPaymentGateway implements PaymentGateway {
    private static final DateTimeFormatter VNPAY_TIME = DateTimeFormatter
            .ofPattern("yyyyMMddHHmmss").withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

    private final URI payUrl;
    private final String terminal;
    private final String secret;
    private final URI returnUrl;

    public VnpayPaymentGateway(@Value("${vnpay.pay-url}") URI payUrl,
            @Value("${vnpay.tmn-code}") String terminal,
            @Value("${vnpay.hash-secret}") String secret,
            @Value("${vnpay.return-url}") URI returnUrl) {
        this.payUrl = payUrl;
        this.terminal = terminal;
        this.secret = secret;
        this.returnUrl = returnUrl;
    }

    @Override
    public void validateConfiguration() {
        if (terminal.isBlank() || secret.isBlank()) {
            throw new IllegalStateException("VNPAY terminal and signing secret are required");
        }
    }

    @Override
    public String paymentMethod() { return "VNPAY"; }

    @Override
    public Checkout openCheckout(PaymentTransaction transaction, BookingPaymentContext booking, String clientIp) {
        URI link = createCheckout(transaction.getOrderInvoiceNumber(), transaction.getAmount().longValueExact(),
                clientIp, returnToBooking(transaction.getBookingId()), Instant.now(),
                transaction.getExpiresAt().atZone(VNPAY_TIME.getZone()).toInstant());
        return new Checkout(link.toString(), null, null);
    }

    public URI returnToBooking(java.util.UUID bookingId) {
        return org.springframework.web.util.UriComponentsBuilder.fromUri(returnUrl)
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
        return new GatewayPaymentNotification(paymentMethod(), reference, providerRef,
                "VNPAY:" + reference + ":" + providerRef + ":" + result,
                new BigDecimal(amount).movePointLeft(2), paidAt, paid, "VNPAY_RESULT_" + result);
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
