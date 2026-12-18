package com.cinema.payment_service.controller;

import com.cinema.payment_service.dto.request.SepayIncomingTransferRequest;
import com.cinema.payment_service.entity.PaymentTransaction;
import com.cinema.payment_service.services.PaymentSessionService;
import com.cinema.payment_service.services.VietQrService;
import com.cinema.payment_service.support.PaymentGateway;
import com.cinema.payment_service.support.RefundablePaymentGateway;
import com.cinema.payment_service.support.SepayPaymentGateway;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class PaymentControllerSepayTest {
    private static final String PATH = "/api/payments/webhooks";
    private static final String TRANSFER = """
            {
              "id": 218,
              "gateway": "Vietcombank",
              "transferType": "in",
              "accountNumber": "001234567",
              "subAccount": null,
              "code": "cs0123456789abcdef01234567",
              "transferAmount": 200000,
              "transactionDate": "2026-12-17 18:00:00"
            }
            """;

    private final PaymentSessionService sessions = mock(PaymentSessionService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(
            new PaymentController(mock(VietQrService.class), sessions))
            .build();

    @Test
    void sharedWebhookAlsoAcceptsVnpayIpn() throws Exception {
        when(sessions.handleVnpayIpn(Map.of("vnp_TxnRef", "PAY-123")))
                .thenReturn(Map.of("RspCode", "00"));
        mvc.perform(get(PATH).param("vnp_TxnRef", "PAY-123"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"RspCode\":\"00\"}"));
        mvc.perform(get(PATH).param("vnp_TxnRef", "PAY-123", "PAY-456"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"RspCode\":\"97\",\"Message\":\"Invalid parameters\"}"));
    }

    @Test
    void gatewayBuildsVietQrWithTheOrderCodeAndFinalAmount() {
        PaymentGateway gateway = new SepayPaymentGateway("Vietcombank", "001234567", "test-key", "", "", true, false);
        UUID bookingId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        String code = SepayPaymentGateway.orderCode(bookingId, attemptId);
        var transaction = new PaymentTransaction();
        transaction.setOrderInvoiceNumber(code);
        transaction.setAmount(new BigDecimal("200000.00"));

        var checkout = gateway.openCheckout(transaction, null, null);

        assertEquals("SEPAY", gateway.paymentMethod());
        assertTrue(code.matches("CS[0-9A-F]{24}"));
        assertEquals(code, SepayPaymentGateway.orderCode(bookingId, attemptId));
        assertEquals("https://vietqr.app/img?acc=001234567&bank=Vietcombank&amount=200000&des=" + code,
                checkout.getPayUrl());
        assertEquals("{\"qrCodeUrl\":\"" + checkout.getPayUrl() + "\"}", checkout.getResponsePayloadJson());
    }

    @Test
    void refundableGatewayWaitsForSepayToConfirmTheRefund() {
        UUID accountId = UUID.randomUUID();
        var gateway = new SepayPaymentGateway("VietinBank", "001234567", "test-key", "test-token",
                accountId.toString(), true, true);
        String apiUrl = "https://userapi-sandbox.sepay.vn/v2";
        var builder = RestClient.builder().baseUrl(apiUrl);
        var server = MockRestServiceServer.bindTo(builder).build();
        ReflectionTestUtils.setField(gateway, "queryClient", builder.build());
        RefundablePaymentGateway refundableGateway = gateway;
        var transaction = new PaymentTransaction();
        transaction.setId(UUID.randomUUID());
        transaction.setPaymentMethod("SEPAY");
        transaction.setSepayTransactionId(UUID.randomUUID());
        transaction.setAmount(new BigDecimal("200000"));
        var amount = new BigDecimal("50000");
        String response = """
                {"status":"success","data":{"refund_id":"RF-TEST","amount":50000,"currency":"VND","status":"%s"}}
                """;
        server.expect(requestTo(apiUrl + "/transactions/" + transaction.getSepayTransactionId() + "/refund"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Idempotency-Key", "cinemastar-refund-" + transaction.getId()))
                .andRespond(withSuccess(response.formatted("pending"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(apiUrl + "/bank-accounts/" + accountId + "/refunds/RF-TEST"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(response.formatted("succeeded"), MediaType.APPLICATION_JSON));

        var pending = refundableGateway.refund(transaction, amount, "CUSTOMER_REQUEST", null);

        assertTrue(pending.processing());
        assertFalse(pending.completed());
        assertTrue(gateway.queryRefundStatus(pending.getProviderTransactionNumber(), amount).completed());
        server.verify();
    }

    @Test
    void incomingTransferIsForwardedToPaymentSessionService() throws Exception {
        when(sessions.handleSepayIncomingTransfer(eq("Apikey test-key"), any()))
                .thenReturn(HttpStatus.CREATED);
        mvc.perform(post(PATH).header("Authorization", "Apikey test-key")
                        .contentType("application/json").content(TRANSFER))
                .andExpect(status().isCreated())
                .andExpect(content().json("{\"success\":true}"));
        verify(sessions).handleSepayIncomingTransfer(eq("Apikey test-key"), argThat(transfer ->
                transfer.id().equals(218L) && transfer.code().equals("cs0123456789abcdef01234567")
                        && transfer.transferAmount().intValueExact() == 200000));
    }

    @Test
    void unauthorizedStatusIsReturnedToSepay() throws Exception {
        when(sessions.handleSepayIncomingTransfer(eq("Apikey wrong"), any())).thenReturn(HttpStatus.UNAUTHORIZED);
        mvc.perform(post(PATH).header("Authorization", "Apikey wrong")
                        .contentType("application/json").content(TRANSFER))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void gatewayValidatesAuthenticationAndMatchesIncomingTransfers() {
        var gateway = new SepayPaymentGateway("Vietcombank", "001234567", "test-key", "", "", true, false);
        assertFalse(gateway.accepts("Apikey wrong"));
        assertTrue(gateway.accepts("Apikey test-key"));
        var transfer = new SepayIncomingTransferRequest(218L, "in", "001234567", null,
                "cs0123456789abcdef01234567", null, BigDecimal.valueOf(200000), "2026-12-17 18:00:00", "BANK-01");
        var notice = gateway.decodeIncomingTransfer(transfer).orElseThrow();
        assertEquals("CS0123456789ABCDEF01234567", notice.orderReference());
        assertEquals("SEPAY:218", notice.eventKey());
        assertEquals("BANK-01", notice.bankReference());
        assertTrue(gateway.decodeIncomingTransfer(new SepayIncomingTransferRequest(
                219L, "out", "001234567", null, transfer.code(), null, transfer.transferAmount(),
                transfer.transactionDate(), null)).isEmpty());
    }

    @Test
    void gatewayUsesOnlyAnUnambiguousCompleteCodeFromTheTransferContent() {
        var gateway = new SepayPaymentGateway("MBBank", "001234567", "test-key", "", "", true, false);
        String code = "CS0123456789ABCDEF01234567";
        var transfer = new SepayIncomingTransferRequest(219L, "in", "001234567", null, null,
                code + "- Ma GD ACSP/ test", BigDecimal.valueOf(210000), "2026-12-18 14:15:00", "BANK-02");

        assertEquals(code, gateway.decodeIncomingTransfer(transfer).orElseThrow().orderReference());
        for (String ambiguous : new String[]{code + " CSFFFFFFFFFFFFFFFFFFFFFFFF", "X" + code, code + "F"}) {
            assertTrue(gateway.decodeIncomingTransfer(new SepayIncomingTransferRequest(
                    transfer.id(), transfer.transferType(), transfer.accountNumber(), null, null, ambiguous,
                    transfer.transferAmount(), transfer.transactionDate(), transfer.referenceCode())).isEmpty());
        }
    }
}
