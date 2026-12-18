package com.cinema.payment_service.controller;

import com.cinema.Enum.SuccessMessage;
import com.cinema.payment_service.dto.request.CreatePaymentSessionRequest;
import com.cinema.payment_service.dto.request.CinemaRevenueReportRequest;
import com.cinema.payment_service.dto.request.FilmRevenueReportRequest;
import com.cinema.payment_service.dto.request.PaymentSessionField;
import com.cinema.payment_service.dto.request.PromotionPreviewRequest;
import com.cinema.payment_service.dto.request.RefundPaymentRequest;
import com.cinema.payment_service.dto.request.SepayIncomingTransferRequest;
import com.cinema.payment_service.dto.response.CinemaRevenueReportResponse;
import com.cinema.payment_service.dto.response.FilmRevenueReportResponse;
import com.cinema.payment_service.dto.response.PromotionSelectionResponse;
import com.cinema.payment_service.dto.response.PromotionPreviewResponse;
import com.cinema.payment_service.dto.response.PaymentSessionResponse;
import com.cinema.payment_service.dto.response.VietQrBankResponse;
import com.cinema.payment_service.services.PaymentSessionService;
import com.cinema.payment_service.services.VietQrService;
import com.cinema.controller.BaseController;
import com.cinema.dto.request.PageRequest;
import com.cinema.dto.response.APIResponse;
import com.cinema.dto.response.ActionMessageResponse;
import com.cinema.dto.response.PageResponse;
import com.cinema.excel.ExcelExportUtils;
import com.cinema.http.HeaderNames;
import com.cinema.http.RequestAuthUtils;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.UUID;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.RequestParam;

@RestController
@RequestMapping("/api/payments")
@RequiredArgsConstructor
public class PaymentController extends BaseController {

    private final VietQrService vietQrService;
    private final PaymentSessionService paymentSessionService;

    @GetMapping("/webhooks")
    public Map<String, String> receiveVnpayIpn(@RequestParam MultiValueMap<String, String> parameters) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (var parameter : parameters.entrySet()) {
            if (!parameter.getKey().startsWith("vnp_")) {
                continue;
            }
            if (parameter.getValue().size() != 1) {
                return Map.of("RspCode", "97", "Message", "Invalid parameters");
            }
            fields.put(parameter.getKey(), parameter.getValue().get(0));
        }
        return paymentSessionService.handleVnpayIpn(fields);
    }
    @PostMapping(path = "/webhooks", consumes = "application/json")
    public ResponseEntity<Map<String, Boolean>> receiveSepayIncomingTransfer(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody SepayIncomingTransferRequest request) {
        var status = paymentSessionService.handleSepayIncomingTransfer(authorization, request);
        return ResponseEntity.status(status).body(Map.of("success", status.is2xxSuccessful()));
    }

    @GetMapping("/vietqr/banks")
    public ResponseEntity<APIResponse<java.util.List<VietQrBankResponse>>> getVietQrBanks() {
        return ok(SuccessMessage.VIETQR_BANKS_FETCHED, vietQrService.getBanks());
    }

    @PostMapping("/sessions")
    public ResponseEntity<APIResponse<ActionMessageResponse>> createSession(
            HttpServletRequest servletRequest,
            @Valid @RequestBody CreatePaymentSessionRequest request) {
        UUID requesterUserId = RequestAuthUtils.requireUserId(servletRequest);
        String requesterRole = RequestAuthUtils.requireRoleHeader(servletRequest);
        return created(SuccessMessage.PAYMENT_SESSION_CREATED,
                paymentSessionService.createSession(request, requesterUserId, requesterRole));
    }

    @GetMapping("/sessions/{bookingId}")
    public ResponseEntity<APIResponse<PaymentSessionResponse>> getSession(
            HttpServletRequest servletRequest,
            @PathVariable UUID bookingId) {
        UUID requesterUserId = RequestAuthUtils.requireUserId(servletRequest);
        String requesterRole = RequestAuthUtils.requireRoleHeader(servletRequest);
        return ok(SuccessMessage.PAYMENT_SESSION_FETCHED,
                paymentSessionService.getSession(bookingId, requesterUserId, requesterRole));
    }

    @PostMapping("/sessions/{bookingId}/complete")
    public ResponseEntity<APIResponse<ActionMessageResponse>> completeSession(
            HttpServletRequest servletRequest,
            @PathVariable UUID bookingId) {
        UUID requesterUserId = RequestAuthUtils.requireUserId(servletRequest);
        RequestAuthUtils.requireAnyRole(servletRequest, HeaderNames.ROLE_STAFF, HeaderNames.ROLE_MANAGER, HeaderNames.ROLE_ADMIN);
        String requesterRole = RequestAuthUtils.requireRoleHeader(servletRequest);
        return ok(SuccessMessage.PAYMENT_SESSION_COMPLETED,
                paymentSessionService.completeSession(bookingId, requesterUserId, requesterRole));
    }

    @RequestMapping(path = "/me/sessions/search", method = RequestMethod.QUERY)
    public ResponseEntity<APIResponse<PageResponse<PaymentSessionResponse>>> searchMySessions(
            HttpServletRequest servletRequest,
            @Valid @RequestBody PageRequest<PaymentSessionField> request) {
        UUID requesterUserId = RequestAuthUtils.requireUserId(servletRequest);
        return ok(SuccessMessage.PAYMENT_SESSIONS_SEARCHED,
                paymentSessionService.searchMySessions(request, requesterUserId));
    }

    @PostMapping("/sessions/{bookingId}/refund")
    public ResponseEntity<APIResponse<ActionMessageResponse>> requestRefund(
            HttpServletRequest servletRequest,
            @PathVariable UUID bookingId,
            @RequestBody(required = false) RefundPaymentRequest request) {
        UUID requesterUserId = RequestAuthUtils.requireUserId(servletRequest);
        return ok(SuccessMessage.PAYMENT_REFUND_REQUESTED,
                paymentSessionService.requestRefund(bookingId, requesterUserId, request));
    }

    @PostMapping("/sessions/{bookingId}/refund/complete")
    public ResponseEntity<APIResponse<ActionMessageResponse>> completeRefund(
            HttpServletRequest servletRequest,
            @PathVariable UUID bookingId) {
        RequestAuthUtils.requireRole(servletRequest, HeaderNames.ROLE_ADMIN);
        ActionMessageResponse result = paymentSessionService.completeRefund(bookingId);
        if (SuccessMessage.PAYMENT_REFUND_REQUESTED.getMessage().equals(result.getMessage())) {
            return ResponseEntity.accepted()
                    .body(ok(SuccessMessage.PAYMENT_REFUND_REQUESTED, result).getBody());
        }
        return ok(SuccessMessage.PAYMENT_REFUND_COMPLETED, result);
    }

    @RequestMapping(path = "/revenues/cinemas/search", method = RequestMethod.QUERY)
    public ResponseEntity<APIResponse<CinemaRevenueReportResponse>> getAllCinemaRevenueReport(
            HttpServletRequest servletRequest,
            @Valid @RequestBody CinemaRevenueReportRequest request) {
        RequestAuthUtils.requireRole(servletRequest, HeaderNames.ROLE_ADMIN);
        return ok(SuccessMessage.CINEMA_REVENUE_REPORT_FETCHED, paymentSessionService.getAllCinemaRevenueReport(request));
    }

    @RequestMapping(path = "/revenues/cinemas/me/search", method = RequestMethod.QUERY)
    public ResponseEntity<APIResponse<CinemaRevenueReportResponse>> getMyCinemaRevenueReport(
            HttpServletRequest servletRequest,
            @Valid @RequestBody CinemaRevenueReportRequest request) {
        UUID requesterUserId = RequestAuthUtils.requireUserId(servletRequest);
        RequestAuthUtils.requireRole(servletRequest, HeaderNames.ROLE_MANAGER);
        return ok(SuccessMessage.CINEMA_REVENUE_REPORT_FETCHED,
                paymentSessionService.getMyCinemaRevenueReport(request, requesterUserId));
    }

    @PostMapping("/revenues/cinemas/export")
    public ResponseEntity<byte[]> exportCinemaRevenueReport(
            HttpServletRequest servletRequest,
            @Valid @RequestBody CinemaRevenueReportRequest request) {
        RequestAuthUtils.requireAnyRole(servletRequest, HeaderNames.ROLE_ADMIN, HeaderNames.ROLE_MANAGER);
        byte[] file = paymentSessionService.exportCinemaRevenueReport(request, servletRequest);
        return ExcelExportUtils.buildDownloadResponse(file, "payment_revenue_report.xlsx");
    }

    @RequestMapping(path = "/revenues/films/search", method = RequestMethod.QUERY)
    public ResponseEntity<APIResponse<FilmRevenueReportResponse>> searchFilmRevenueReport(
            HttpServletRequest servletRequest,
            @Valid @RequestBody FilmRevenueReportRequest request) {
        RequestAuthUtils.requireAnyRole(servletRequest, HeaderNames.ROLE_ADMIN, HeaderNames.ROLE_MANAGER, HeaderNames.ROLE_STAFF);
        return ok(SuccessMessage.CINEMA_REVENUE_REPORT_FETCHED,
                paymentSessionService.searchFilmRevenueReport(request, servletRequest));
    }

    @PostMapping("/revenues/films/export")
    public ResponseEntity<byte[]> exportFilmRevenueReport(
            HttpServletRequest servletRequest,
            @Valid @RequestBody FilmRevenueReportRequest request) {
        RequestAuthUtils.requireAnyRole(servletRequest, HeaderNames.ROLE_ADMIN, HeaderNames.ROLE_MANAGER, HeaderNames.ROLE_STAFF);
        byte[] file = paymentSessionService.exportFilmRevenueReport(request, servletRequest);
        return ExcelExportUtils.buildDownloadResponse(file, "payment_film_revenue_report.xlsx");
    }

    @PostMapping("/promotions/preview")
    public ResponseEntity<APIResponse<PromotionPreviewResponse>> previewPromotion(
            HttpServletRequest servletRequest,
            @Valid @RequestBody PromotionPreviewRequest request) {
        UUID requesterUserId = RequestAuthUtils.requireUserId(servletRequest);
        return ok(SuccessMessage.PROMOTION_PREVIEW_FETCHED,
                paymentSessionService.previewPromotion(request, requesterUserId));
    }

    @GetMapping("/bookings/{bookingId}/promotions")
    public ResponseEntity<APIResponse<PromotionSelectionResponse>> listSelectablePromotions(
            HttpServletRequest servletRequest,
            @PathVariable UUID bookingId) {
        UUID requesterUserId = RequestAuthUtils.requireUserId(servletRequest);
        return ok(SuccessMessage.PROMOTION_OPTIONS_FETCHED,
                paymentSessionService.listSelectablePromotions(bookingId, requesterUserId));
    }

}
