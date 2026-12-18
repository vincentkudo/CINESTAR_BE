package com.cinema.payment_service.support;

import com.cinema.payment_service.repository.PaymentReconciliationRepository;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.cinema.payment_service.support.VnpayPaymentGateway.QueryState.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class VnpayQueryResponseTest {
    private static final String SECRET = "local-test-secret";
    private final VnpayPaymentGateway gateway = new VnpayPaymentGateway(
            URI.create("https://example.com/payment"), "TERMINAL", SECRET, URI.create("https://example.com/return"),
            mock(PaymentReconciliationRepository.class));

    @Test
    void verifiesPaidAndFailedResponsesAndRejectsAlteredAmounts() {
        var paid = signedResponse("00");
        var result = gateway.interpretQueryResponse("PAY-1", paid);
        assertEquals(PAID, result.state());
        assertEquals("100.00", result.notification().amount().toPlainString());
        paid.put("vnp_Amount", "20000");
        assertEquals(UNKNOWN, gateway.interpretQueryResponse("PAY-1", paid).state());
        assertEquals(FAILED, gateway.interpretQueryResponse("PAY-1", signedResponse("02")).state());
    }

    @Test
    void missingTransactionIsUnconfirmed() {
        assertEquals(UNKNOWN, gateway.interpretQueryResponse("PAY-1", Map.of("vnp_ResponseCode", "91")).state());
    }

    private Map<String, String> signedResponse(String status) {
        var fields = List.of("vnp_ResponseId", "vnp_Command", "vnp_ResponseCode", "vnp_Message", "vnp_TmnCode",
                "vnp_TxnRef", "vnp_Amount", "vnp_BankCode", "vnp_PayDate", "vnp_TransactionNo",
                "vnp_TransactionType", "vnp_TransactionStatus", "vnp_OrderInfo", "vnp_PromotionCode",
                "vnp_PromotionAmount");
        var values = List.of("response", "querydr", "00", "OK", "TERMINAL", "PAY-1", "10000", "NCB",
                "20261211200000", "123", "01", status, "CinemaStar PAY-1", "", "");
        var response = new LinkedHashMap<String, String>();
        for (int i = 0; i < fields.size(); i++) {
            response.put(fields.get(i), values.get(i));
        }
        response.put("vnp_SecureHash", VnpaySignature.sign(String.join("|", values), SECRET));
        return response;
    }
}
