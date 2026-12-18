package com.cinema.payment_service.services.impl;

import com.cinema.Enum.SuccessMessage;
import com.cinema.exception.BusinessException;
import com.cinema.exception.ErrorCode;
import com.cinema.payment_service.dto.request.CinemaRevenueField;
import com.cinema.payment_service.dto.request.CinemaRevenueReportRequest;
import com.cinema.payment_service.dto.request.CreatePaymentSessionRequest;
import com.cinema.payment_service.dto.request.FilmRevenueField;
import com.cinema.payment_service.dto.request.FilmRevenueReportRequest;
import com.cinema.payment_service.dto.request.PaymentSessionField;
import com.cinema.payment_service.dto.request.PromotionPreviewRequest;
import com.cinema.payment_service.dto.request.RefundPaymentRequest;
import com.cinema.payment_service.dto.request.SepayIncomingTransferRequest;
import com.cinema.payment_service.dto.response.CinemaRevenueItemResponse;
import com.cinema.payment_service.dto.response.CinemaRevenueReportResponse;
import com.cinema.payment_service.dto.response.CinemaRevenueSummaryResponse;
import com.cinema.payment_service.dto.response.FilmRevenueItemResponse;
import com.cinema.payment_service.dto.response.FilmRevenueReportResponse;
import com.cinema.payment_service.dto.response.FilmRevenueSummaryResponse;
import com.cinema.payment_service.dto.response.PaymentSessionResponse;
import com.cinema.payment_service.dto.response.PromotionSelectionResponse;
import com.cinema.payment_service.dto.response.PromotionPreviewResponse;
import com.cinema.dto.request.PageRequest;
import com.cinema.dto.request.DateRange;
import com.cinema.dto.request.FilterField;
import com.cinema.dto.request.SortField;
import com.cinema.dto.response.ActionMessageResponse;
import com.cinema.dto.response.PageResponse;
import com.cinema.excel.ExcelExportUtils;
import com.cinema.payment_service.entity.PaymentTransaction;
import com.cinema.payment_service.entity.Promotion;
import com.cinema.payment_service.entity.PaymentTransactionPromotion;
import com.cinema.payment_service.enums.PaymentTransactionStatus;
import com.cinema.payment_service.grpc.CinemaGrpcClient;
import com.cinema.payment_service.grpc.BookingGrpcClient;
import com.cinema.payment_service.grpc.FilmGrpcClient;
import com.cinema.payment_service.grpc.FilmMetadata;
import com.cinema.payment_service.grpc.UserGrpcClient;
import com.cinema.payment_service.mapper.PaymentMapper;
import com.cinema.payment_service.repository.PaymentTransactionRepository;
import com.cinema.payment_service.repository.PaymentTransactionRepositoryImpl;
import com.cinema.payment_service.repository.PaymentTransactionPromotionRepository;
import com.cinema.payment_service.repository.PromotionRepository;
import com.cinema.payment_service.services.PaymentCustomerRankSettlementOutboxService;
import com.cinema.payment_service.services.PaymentSessionService;
import com.cinema.messaging.PaymentSucceededEvent;
import com.cinema.payment_service.messaging.PaymentSucceededOutboxEntry;
import com.cinema.payment_service.messaging.PaymentSucceededOutboxRepository;
import com.cinema.payment_service.entity.PaymentRefundOutboxEntry;
import com.cinema.payment_service.repository.PaymentRefundOutboxRepository;
import com.cinema.payment_service.support.GatewayPaymentNotification;
import com.cinema.payment_service.support.GatewayPaymentNotification.Outcome;
import com.cinema.payment_service.support.PaymentGateway;
import com.cinema.payment_service.support.PaymentGatewayRegistry;
import com.cinema.payment_service.support.SepayPaymentGateway;
import com.cinema.payment_service.support.VnpayPaymentGateway;
import com.cinema.payment_service.support.PromotionEngine;
import com.cinema.payment_service.support.PromotionQuote;
import com.cinema.payment_service.support.RevenueReportSupport;
import com.cinema.http.HeaderNames;
import com.cinema.http.RequestAuthUtils;
import com.cinema.text.SearchTextUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.EnumSet;
import java.util.UUID;
import java.time.Instant;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentSessionServiceImpl implements PaymentSessionService {

    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(0, RoundingMode.HALF_UP);
    private static final BigDecimal LOYALTY_POINT_VALUE = BigDecimal.valueOf(1000L);

    private final PaymentTransactionRepository paymentTransactionRepository;
    private final PaymentTransactionRepositoryImpl paymentTransactionRepositoryImpl;
    private final BookingGrpcClient bookingGrpcClient;
    private final CinemaGrpcClient cinemaGrpcClient;
    private final FilmGrpcClient filmGrpcClient;
    private final UserGrpcClient userGrpcClient;
    private final PaymentTransactionPromotionRepository paymentTransactionPromotionRepository;
    private final PromotionRepository promotionRepository;
    private final VnpayPaymentGateway vnpayPaymentGateway;
    private final SepayPaymentGateway sepayPaymentGateway;
    private final PaymentGatewayRegistry paymentGatewayRegistry;
    private final PromotionEngine promotionEngine;
    private final RevenueReportSupport revenueReportSupport;
    private final PaymentMapper paymentMapper;
    private final ObjectMapper objectMapper;
    private final PaymentSucceededOutboxRepository paymentSucceededOutboxRepository;
    private final PaymentRefundOutboxRepository paymentRefundOutboxRepository;
    private final PaymentCustomerRankSettlementOutboxService paymentCustomerRankSettlementOutboxService;

    @Override
    @Transactional
    public ActionMessageResponse createSession(CreatePaymentSessionRequest request, UUID requesterUserId,
            String requesterRole) {
        if (request == null || request.getBookingId() == null || requesterUserId == null) {
            log.warn(
                    "PAYMENT_SESSION_CREATE_REJECTED reason=missing_required_input bookingId={} requesterUserId={} requesterRole={} loyaltyPointsUsed={}",
                    request == null ? null : request.getBookingId(),
                    requesterUserId,
                    requesterRole,
                    request == null ? null : request.getLoyaltyPointsUsed());
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }

        UUID bookingId = request.getBookingId();
        PaymentGateway gateway = paymentGatewayRegistry.resolve(request.getPaymentMethod());
        String method = gateway.paymentMethod();
        try {
            gateway.validateConfiguration();
        } catch (IllegalStateException exception) {
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }
        paymentTransactionRepository.lockCheckout(bookingId);
        String requestedPromotionCode = normalizePromotionCode(request.getPromotionCode());
        UUID requestedPromotionId = request.getPromotionId();
        validateRequestedLoyaltyPointsUnit(request.getLoyaltyPointsUsed());
        long requestedLoyaltyPointsUsed = normalizeRequestedLoyaltyPoints(request.getLoyaltyPointsUsed());
        BookingGrpcClient.BookingPaymentContext bookingContext = bookingGrpcClient.getBookingPaymentContext(bookingId);
        ensureRequesterCanCreateSessionForBooking(requesterUserId, requesterRole, bookingContext);
        UUID idempotencyKey = request.getIdempotencyKey();
        String invoiceNumber = idempotencyKey == null ? null : gateway.createOrderReference(bookingId, idempotencyKey);
        String fingerprint = idempotencyKey == null ? null
                : requestedPromotionId + "|" + requestedLoyaltyPointsUsed + "|" + requestedPromotionCode;
        if (invoiceNumber != null) {
            PaymentTransaction previous = paymentTransactionRepository.findByOrderInvoiceNumber(invoiceNumber)
                    .orElse(null);
            if (previous != null) {
                if (!fingerprint.equals(previous.getCheckoutRequestFingerprint())) {
                    throw new BusinessException(ErrorCode.BAD_REQUEST);
                }
                if (requiresTransactionOwnershipCheck(requesterRole)) {
                    ensureRequesterOwnsTransaction(previous, requesterUserId);
                }
                return ActionMessageResponse.builder()
                        .message(SuccessMessage.PAYMENT_SESSION_CREATED.getMessage())
                        .build();
            }
        }
        if (paymentTransactionRepository.findFirstByBookingIdAndStatusOrderByTimeCreatedDesc(
                bookingId, PaymentTransactionStatus.PAID).isPresent()) {
            return ActionMessageResponse.builder()
                    .message(SuccessMessage.PAYMENT_SESSION_CREATED.getMessage())
                    .build();
        }
        ensureBookable(bookingContext);

        if ("PAID".equalsIgnoreCase(bookingContext.paymentStatus())
                || "CONFIRMED".equalsIgnoreCase(bookingContext.bookingStatus())) {
            paymentTransactionRepository.findFirstByBookingIdAndStatusOrderByTimeCreatedDesc(
                    bookingId,
                    PaymentTransactionStatus.PAID)
                    .orElseGet(() -> paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId)
                            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND)));
            return ActionMessageResponse.builder()
                    .message(SuccessMessage.PAYMENT_SESSION_CREATED.getMessage())
                    .build();
        }

        PaymentTransaction latest = paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId)
                .orElse(null);
        if (latest != null) {
            if (requiresTransactionOwnershipCheck(requesterRole)) {
                ensureRequesterOwnsTransaction(latest, requesterUserId);
            }
            if (idempotencyKey == null && isReusable(latest, bookingContext, method)
                    && canReuseLatestTransaction(
                            latest,
                            requestedPromotionId,
                            requestedPromotionCode,
                            requestedLoyaltyPointsUsed)) {
                validateRequestedLoyaltyPoints(bookingContext.userId(), requestedLoyaltyPointsUsed);
                syncBookingPromotionSnapshot(
                        bookingContext,
                        latest,
                        null,
                        resolveSnapshotPayableAmount(latest));
                return ActionMessageResponse.builder()
                        .message(SuccessMessage.PAYMENT_SESSION_CREATED.getMessage())
                        .build();
            }
        }

        PaymentTransaction transaction = new PaymentTransaction();
        transaction.setBookingId(bookingContext.bookingId());
        transaction.setShowtimeId(bookingContext.showtimeId());
        transaction.setCinemaId(bookingContext.cinemaId());
        transaction.setFilmId(bookingContext.filmId());
        transaction.setUserId(bookingContext.userId());
        transaction.setAmount(normalizeAmount(bookingContext.finalAmount()));
        transaction.setTicketSubtotalSnapshot(normalizeAmount(bookingContext.ticketSubtotal()));
        transaction.setProductSubtotalSnapshot(normalizeAmount(bookingContext.productSubtotal()));
        transaction.setCurrency("VND");
        transaction.setPaymentMethod(method);
        transaction.setOrderInvoiceNumber(
                invoiceNumber != null ? invoiceNumber : gateway.createOrderReference(bookingId, null));
        transaction.setCheckoutRequestFingerprint(fingerprint);
        transaction.setStatus(PaymentTransactionStatus.PENDING);
        LocalDateTime holdUntil = bookingContext.reservedUntil();
        if (holdUntil == null || !holdUntil.minusMinutes(1).isAfter(LocalDateTime.now())) {
            throw new BusinessException(ErrorCode.BOOKING_EXPIRED);
        }
        transaction.setExpiresAt(holdUntil.minusMinutes(1));

        List<PromotionQuote> appliedPromotions = applyPromotionIfNeeded(
                transaction,
                requestedPromotionId,
                requestedPromotionCode,
                bookingContext,
                requesterUserId);
        applyLoyaltyPointsIfNeeded(transaction, requestedLoyaltyPointsUsed);
        gateway.validateCheckoutAmount(transaction.getAmount());
        syncBookingPromotionSnapshot(
                bookingContext,
                transaction,
                appliedPromotions,
                resolveSnapshotPayableAmount(transaction));

        var attributes = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        String clientIp = attributes instanceof org.springframework.web.context.request.ServletRequestAttributes servlet
                ? servlet.getRequest().getRemoteAddr()
                : "127.0.0.1";
        var checkout = gateway.openCheckout(transaction, bookingContext, clientIp);
        transaction.setPayUrl(checkout.getPayUrl());
        transaction.setCheckoutPayloadJson(checkout.getRequestPayloadJson());
        transaction.setResponsePayloadJson(checkout.getResponsePayloadJson());
        PaymentTransaction savedTransaction = paymentTransactionRepository.saveAndFlush(transaction);
        gateway.onCheckoutSaved(savedTransaction);
        savePromotionSnapshots(savedTransaction, appliedPromotions);
        return ActionMessageResponse.builder()
                .message(SuccessMessage.PAYMENT_SESSION_CREATED.getMessage())
                .build();
    }

    @Override
    @Transactional(readOnly = true)
    public PaymentSessionResponse getSession(UUID bookingId, UUID requesterUserId, String requesterRole) {
        if (bookingId == null || requesterUserId == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }
        PaymentTransaction transaction = paymentSucceededOutboxRepository.findByBookingId(bookingId)
                .flatMap(entry -> paymentTransactionRepository.findById(entry.getId()))
                .or(() -> paymentTransactionRepository.findFirstByBookingIdAndStatusOrderByTimeCreatedDesc(
                        bookingId, PaymentTransactionStatus.PAID))
                .or(() -> paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        ensureRequesterCanViewSession(transaction, requesterUserId, requesterRole);
        return toPaymentSessionResponse(transaction);
    }

    @Override
    @Transactional
    public ActionMessageResponse completeSession(UUID bookingId, UUID requesterUserId, String requesterRole) {
        if (bookingId == null || requesterUserId == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }

        paymentTransactionRepository.lockCheckout(bookingId);
        PaymentTransaction transaction = paymentTransactionRepository
                .findFirstByBookingIdOrderByTimeCreatedDesc(bookingId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        ensureRequesterCanCompleteSession(transaction, requesterUserId, requesterRole);
        if ("VNPAY".equals(transaction.getPaymentMethod())
                || SepayPaymentGateway.METHOD.equals(transaction.getPaymentMethod())) {
            throw new BusinessException(ErrorCode.PAYMENT_SESSION_STATUS_INVALID);
        }

        if (transaction.getStatus() == PaymentTransactionStatus.PAID) {
            return ActionMessageResponse.builder()
                    .message(SuccessMessage.PAYMENT_SESSION_COMPLETED.getMessage())
                    .build();
        }
        if (hasOtherCollectedPayment(transaction)
                || transaction.getStatus() != PaymentTransactionStatus.PENDING) {
            throw new BusinessException(ErrorCode.PAYMENT_SESSION_STATUS_INVALID);
        }
        if (!transaction.getExpiresAt().isAfter(LocalDateTime.now())) {
            throw new BusinessException(ErrorCode.BOOKING_EXPIRED);
        }
        ensurePromotionUsageAvailable(transaction);

        String normalizedRole = normalizeRole(requesterRole);
        transaction.setStatus(PaymentTransactionStatus.PAID);
        transaction.setPaidAt(LocalDateTime.now());
        transaction.setProviderRef(null);
        transaction.setFailureReason(null);
        transaction.setCompletedByUserId(requesterUserId);
        transaction.setCompletedByRole(normalizedRole);
        paymentTransactionRepository.save(transaction);
        log.info(
                "PAYMENT_COMPLETE_MARK_PAID transactionId={} bookingId={} requesterUserId={} requesterRole={} amount={}",
                transaction.getId(),
                transaction.getBookingId(),
                requesterUserId,
                normalizedRole,
                transaction.getAmount());

        enqueuePaymentSucceeded(transaction, null);
        enqueuePaymentSettlement(transaction, "completeSession");
        return ActionMessageResponse.builder()
                .message(SuccessMessage.PAYMENT_SESSION_COMPLETED.getMessage())
                .build();
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<PaymentSessionResponse> searchMySessions(
            PageRequest<PaymentSessionField> request,
            UUID requesterUserId) {
        if (requesterUserId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }

        int page = request.getPageOrDefault();
        int size = request.getSizeOrDefault();
        String keyword = request.getNormalizedKeyword();

        List<SortField<PaymentSessionField>> sortFields = request.getSortBy();
        sortFields = sortFields == null ? new ArrayList<>() : new ArrayList<>(sortFields);
        if (sortFields.stream()
                .noneMatch(sort -> sort != null && sort.getField() == PaymentSessionField.TIME_CREATED)) {
            sortFields.add(new SortField<>(PaymentSessionField.TIME_CREATED, "DESC"));
        }

        long totalElements = paymentTransactionRepositoryImpl.countWithFilter(
                requesterUserId, keyword, request.getFilterBy());
        List<PaymentTransaction> sessions = paymentTransactionRepositoryImpl.searchWithPageAndSortAndFilter(
                requesterUserId, keyword, page, size, sortFields, request.getFilterBy());

        int totalPages = totalElements == 0 ? 0 : (int) Math.ceil((double) totalElements / size);

        return PageResponse.<PaymentSessionResponse>builder()
                .data(sessions.stream()
                        .map(transaction -> paymentMapper.toPaymentSessionResponse(
                                transaction,
                                readCheckoutFields(transaction.getCheckoutPayloadJson()),
                                extractCheckoutResponseField(transaction.getResponsePayloadJson(), "qrCodeUrl")))
                        .toList())
                .currentPage(page)
                .totalPages(totalPages)
                .totalElements(totalElements)
                .size(size)
                .hasNext(page < totalPages)
                .hasPrevious(page > 1)
                .build();
    }

    @Override
    @Transactional
    public ActionMessageResponse requestRefund(UUID bookingId, UUID requesterUserId, RefundPaymentRequest request) {
        if (bookingId == null || requesterUserId == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }

        PaymentTransaction transaction = paymentTransactionRepository
                .findFirstByBookingIdOrderByTimeCreatedDesc(bookingId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        ensureRequesterOwnsTransaction(transaction, requesterUserId);

        if (transaction.getStatus() == PaymentTransactionStatus.REFUND_PENDING
                || transaction.getStatus() == PaymentTransactionStatus.REFUNDED) {
            return ActionMessageResponse.builder()
                    .message(SuccessMessage.PAYMENT_REFUND_REQUESTED.getMessage())
                    .build();
        }
        if (transaction.getStatus() != PaymentTransactionStatus.PAID) {
            throw new BusinessException(ErrorCode.REFUND_STATUS_INVALID);
        }

        BigDecimal refundAmount = normalizeAmount(
                request != null && request.getRefundAmount() != null ? request.getRefundAmount()
                        : transaction.getAmount());
        if (refundAmount.compareTo(ZERO) <= 0 || refundAmount.compareTo(normalizeAmount(transaction.getAmount())) > 0) {
            throw new BusinessException(ErrorCode.REFUND_AMOUNT_INVALID);
        }

        transaction.setStatus(PaymentTransactionStatus.REFUND_PENDING);
        transaction.setRefundAmount(refundAmount);
        transaction.setRefundReason(request == null || !StringUtils.hasText(request.getReason())
                ? "CUSTOMER_REQUEST"
                : request.getReason().trim());
        transaction.setFailureReason(null);
        paymentTransactionRepository.save(transaction);
        return ActionMessageResponse.builder()
                .message(SuccessMessage.PAYMENT_REFUND_REQUESTED.getMessage())
                .build();
    }

    @Override
    @Transactional
    public ActionMessageResponse completeRefund(UUID bookingId) {
        if (bookingId == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }
        paymentTransactionRepository.lockCheckout(bookingId);

        PaymentTransaction transaction = paymentTransactionRepository
                .findFirstByBookingIdOrderByTimeCreatedDesc(bookingId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (transaction.getStatus() == PaymentTransactionStatus.REFUNDED) {
            enqueueRefundSettlement(transaction, "completeRefund:alreadyRefunded");
            return ActionMessageResponse.builder()
                    .message(SuccessMessage.PAYMENT_REFUND_COMPLETED.getMessage())
                    .build();
        }
        if (transaction.getStatus() != PaymentTransactionStatus.REFUND_PENDING) {
            throw new BusinessException(ErrorCode.REFUND_STATUS_INVALID);
        }

        BigDecimal refundAmount = normalizeAmount(
                transaction.getRefundAmount() == null ? transaction.getAmount() : transaction.getRefundAmount());
        if (refundAmount.compareTo(ZERO) <= 0 || refundAmount.compareTo(normalizeAmount(transaction.getAmount())) > 0) {
            throw new BusinessException(ErrorCode.REFUND_AMOUNT_INVALID);
        }

        if (SepayPaymentGateway.METHOD.equals(transaction.getPaymentMethod())) {
            var refundJob = paymentRefundOutboxRepository.findById(transaction.getId());
            if (refundJob.isPresent()) {
                if (refundJob.get().getNextAttemptAt() == null) {
                    throw new BusinessException(ErrorCode.REFUND_STATUS_INVALID);
                }
                return refundQueuedResponse();
            }
            if (sepayPaymentGateway.canRefund()) {
                transaction.setRefundAmount(refundAmount);
                paymentRefundOutboxRepository.save(new PaymentRefundOutboxEntry(transaction, "ADMIN_APPROVED", Instant.now()));
                return refundQueuedResponse();
            }
        }
        transaction.setStatus(PaymentTransactionStatus.REFUNDED);
        transaction.setRefundAmount(refundAmount);
        transaction.setRefundedAt(LocalDateTime.now());
        transaction.setFailureReason(null);
        paymentTransactionRepository.save(transaction);
        enqueueRefundSettlement(transaction, "completeRefund");
        return ActionMessageResponse.builder()
                .message(SuccessMessage.PAYMENT_REFUND_COMPLETED.getMessage())
                .build();
    }

    private ActionMessageResponse refundQueuedResponse() {
        return ActionMessageResponse.builder().message(SuccessMessage.PAYMENT_REFUND_REQUESTED.getMessage()).build();
    }

    @Override
    @Transactional(readOnly = true)
    public CinemaRevenueReportResponse getAllCinemaRevenueReport(CinemaRevenueReportRequest request) {
        validateRevenueReportRequest(request);
        List<CinemaGrpcClient.CinemaSummary> cinemas = cinemaGrpcClient.getAllActiveCinemas();
        return buildCinemaRevenueReport(cinemas, request);
    }

    @Override
    @Transactional(readOnly = true)
    public CinemaRevenueReportResponse getMyCinemaRevenueReport(CinemaRevenueReportRequest request,
            UUID requesterUserId) {
        validateRevenueReportRequest(request);
        if (requesterUserId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        List<CinemaGrpcClient.CinemaSummary> cinemas = cinemaGrpcClient.getCinemasByUserId(
                requesterUserId,
                HeaderNames.ROLE_MANAGER);
        return buildCinemaRevenueReport(cinemas, request);
    }

    @Override
    @Transactional(readOnly = true)
    public byte[] exportCinemaRevenueReport(CinemaRevenueReportRequest request, HttpServletRequest httpRequest) {
        validateRevenueReportRequest(request);
        String role = RequestAuthUtils.requireRoleHeader(httpRequest);

        List<CinemaGrpcClient.CinemaSummary> cinemas;
        if (HeaderNames.ROLE_ADMIN.equals(role)) {
            cinemas = cinemaGrpcClient.getAllActiveCinemas();
        } else if (HeaderNames.ROLE_MANAGER.equals(role)) {
            UUID requesterUserId = RequestAuthUtils.requireUserId(httpRequest);
            List<UUID> accessibleCinemaIds = cinemaGrpcClient.getCinemasByUserId(
                    requesterUserId,
                    HeaderNames.ROLE_MANAGER)
                    .stream()
                    .map(CinemaGrpcClient.CinemaSummary::id)
                    .toList();
            if (accessibleCinemaIds == null || accessibleCinemaIds.isEmpty()) {
                throw new BusinessException(ErrorCode.MANAGER_NOT_ASSIGNED_CINEMA);
            }
            cinemas = cinemaGrpcClient.getAllActiveCinemas().stream()
                    .filter(cinema -> cinema != null
                            && cinema.id() != null
                            && accessibleCinemaIds.contains(cinema.id()))
                    .toList();
        } else {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }

        List<CinemaRevenueItemResponse> items = filterSelectedCinemaRevenueItems(
                loadCinemaRevenueItems(cinemas, request),
                request.getSelectedIds());

        return ExcelExportUtils.exportSingleSheet(
                "Báo cáo doanh thu",
                "BÁO CÁO DOANH THU THEO RẠP",
                List.of(
                        "Mã rạp",
                        "Tên rạp",
                        "Tổng giao dịch",
                        "Số giao dịch chờ thanh toán",
                        "Số giao dịch đã thanh toán",
                        "Số giao dịch thất bại",
                        "Số giao dịch hết hạn",
                        "Số giao dịch chờ hoàn tiền",
                        "Số giao dịch đã hoàn tiền",
                        "Tiền vé",
                        "Tiền sản phẩm",
                        "Mã khuyến mãi",
                        "Tên khuyến mãi",
                        "Tiền giảm giá",
                        "Tiền giảm từ điểm",
                        "Tiền đã thu",
                        "Tiền đã hoàn",
                        "Tổng giá trị giao dịch",
                        "Doanh thu thuần"),
                items.stream()
                        .map(item -> Arrays.asList(
                                item.cinemaId(),
                                item.cinemaName(),
                                item.totalTransactions(),
                                item.pendingCount(),
                                item.paidCount(),
                                item.failedCount(),
                                item.expiredCount(),
                                item.refundPendingCount(),
                                item.refundedCount(),
                                item.ticketSubtotalAmount(),
                                item.productSubtotalAmount(),
                                item.promotionCode(),
                                item.promotionName(),
                                item.promotionDiscountAmount(),
                                item.loyaltyPointsDiscountAmount(),
                                item.paidAmount(),
                                item.refundedAmount(),
                                item.grossAmount(),
                                item.netAmount()))
                        .toList());
    }

    @Override
    @Transactional(readOnly = true)
    public FilmRevenueReportResponse searchFilmRevenueReport(FilmRevenueReportRequest request,
            HttpServletRequest httpRequest) {
        validateFilmRevenueReportRequest(request);
        return buildFilmRevenueReport(request, httpRequest);
    }

    @Override
    @Transactional(readOnly = true)
    public byte[] exportFilmRevenueReport(FilmRevenueReportRequest request, HttpServletRequest httpRequest) {
        validateFilmRevenueReportRequest(request);
        List<FilmRevenueItemResponse> pageRequestFilteredItems = filterFilmRevenueItems(
                loadFilmRevenueItems(request, httpRequest),
                request.getPageRequest());
        List<FilmRevenueItemResponse> selectedItems = filterSelectedFilmRevenueItems(
                pageRequestFilteredItems,
                request.getSelectedIds());

        return ExcelExportUtils.exportSingleSheet(
                "Báo cáo doanh thu phim",
                "BÁO CÁO DOANH THU THEO PHIM",
                List.of(
                        "Mã phim",
                        "Tên phim",
                        "Số rạp",
                        "Tổng giao dịch",
                        "Số giao dịch đã thanh toán",
                        "Số giao dịch đã hoàn tiền",
                        "Tiền đã thu"),
                selectedItems.stream()
                        .map(item -> Arrays.asList(
                                item.filmId(),
                                item.filmName(),
                                item.cinemaCount(),
                                item.totalTransactions(),
                                item.paidCount(),
                                item.refundedCount(),
                                item.paidAmount()))
                        .toList());
    }

    @Override
    @Transactional(readOnly = true)
    public PromotionPreviewResponse previewPromotion(PromotionPreviewRequest request, UUID requesterUserId) {
        validateRequestedLoyaltyPoints(requesterUserId, request == null ? null : request.getLoyaltyPointsUsed());
        validateRequestedLoyaltyPointsUnit(request == null ? null : request.getLoyaltyPointsUsed());
        return promotionEngine.previewPromotion(request, requesterUserId);
    }

    @Override
    @Transactional(readOnly = true)
    public PromotionSelectionResponse listSelectablePromotions(UUID bookingId, UUID requesterUserId) {
        if (bookingId == null || requesterUserId == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }
        BookingGrpcClient.BookingPaymentContext bookingContext = bookingGrpcClient.getBookingPaymentContext(bookingId);
        ensureRequesterOwnsBooking(requesterUserId, bookingContext.userId());
        return promotionEngine.listSelectablePromotions(bookingContext, requesterUserId);
    }

    @Override
    @Transactional
    public void expireDueSessions() {
        List<PaymentTransaction> dueTransactions = paymentTransactionRepository.findAllByStatusAndExpiresAtBefore(
                PaymentTransactionStatus.PENDING,
                LocalDateTime.now());
        for (PaymentTransaction transaction : dueTransactions) {
            transaction.setStatus(PaymentTransactionStatus.EXPIRED);
            transaction.setExpiredAt(LocalDateTime.now());
            paymentTransactionRepository.save(transaction);
        }
    }

    @Override
    @Transactional
    public Map<String, String> handleVnpayIpn(Map<String, String> fields) {
        if (!vnpayPaymentGateway.verifyNotification(fields)) {
            return VnpayPaymentGateway.ack("97", "Invalid signature");
        }
        GatewayPaymentNotification notice;
        try {
            notice = vnpayPaymentGateway.decodeNotification(fields);
        } catch (IllegalArgumentException | java.time.DateTimeException exception) {
            return VnpayPaymentGateway.ack("99", "Invalid payment details");
        }
        return vnpayPaymentGateway.acknowledge(applyGatewayNotification(notice));
    }

    @Override
    @Transactional
    public HttpStatus handleSepayIncomingTransfer(String authorization, SepayIncomingTransferRequest request) {
        if (!sepayPaymentGateway.accepts(authorization)) {
            return HttpStatus.UNAUTHORIZED;
        }
        Optional<GatewayPaymentNotification> incomingTransfer;
        try {
            incomingTransfer = sepayPaymentGateway.decodeIncomingTransfer(request);
        } catch (IllegalArgumentException | java.time.DateTimeException exception) {
            return HttpStatus.BAD_REQUEST;
        }
        incomingTransfer.ifPresent(notice -> {
            Outcome outcome = applyGatewayNotification(notice);
            if (outcome == Outcome.ORDER_NOT_FOUND || outcome == Outcome.AMOUNT_MISMATCH) {
                log.warn("SePay transfer requires reconciliation id={} outcome={}", notice.providerReference(), outcome);
            }
        });
        return HttpStatus.CREATED;
    }

    @Override
    @Transactional
    public Outcome applyGatewayNotification(GatewayPaymentNotification notice) {
        String reference = notice.orderReference();
        UUID bookingId = paymentTransactionRepository.findBookingIdByOrderInvoiceNumber(reference).orElse(null);
        if (bookingId == null) {
            return Outcome.ORDER_NOT_FOUND;
        }
        if (SepayPaymentGateway.METHOD.equals(notice.paymentMethod())) {
            String identity = notice.bankReference() == null ? notice.eventKey()
                    : "SEPAY:" + notice.bankReference() + ":" + notice.paidAt() + ":" + notice.amount().stripTrailingZeros();
            UUID eventLock = UUID.nameUUIDFromBytes(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            paymentTransactionRepository.lockCheckout(eventLock);
            if (paymentTransactionRepository.existsByPaymentMethodAndWebhookEventKey(
                    notice.paymentMethod(), notice.eventKey())
                    || (notice.bankReference() != null
                    && paymentTransactionRepository.existsByPaymentMethodAndSepayBankReferenceAndPaidAtAndAmount(
                            notice.paymentMethod(), notice.bankReference(), notice.paidAt(), notice.amount()))) {
                return Outcome.ALREADY_PROCESSED;
            }
        }
        paymentTransactionRepository.lockCheckout(bookingId);
        PaymentTransaction transaction = paymentTransactionRepository.findLockedByOrderInvoiceNumber(reference)
                .orElse(null);
        if (transaction == null || !notice.paymentMethod().equals(transaction.getPaymentMethod())) {
            return Outcome.ORDER_NOT_FOUND;
        }
        if ((notice.paid() || notice.amount() != null)
                && (notice.amount() == null || transaction.getAmount() == null
                        || transaction.getAmount().compareTo(notice.amount()) != 0)) {
            return Outcome.AMOUNT_MISMATCH;
        }
        PaymentTransactionStatus status = transaction.getStatus();
        if (status == PaymentTransactionStatus.PAID || status == PaymentTransactionStatus.REFUND_PENDING
                || status == PaymentTransactionStatus.REFUNDED || isDuplicateWebhook(transaction, notice.eventKey())) {
            return Outcome.ALREADY_PROCESSED;
        }
        if (notice.paid()) {
            if (SepayPaymentGateway.METHOD.equals(notice.paymentMethod())) {
                transaction.setSepayBankReference(notice.bankReference());
            }
            recordGatewayPayment(transaction, notice.providerReference(), notice.paidAt(), notice.eventKey());
        } else if (status == PaymentTransactionStatus.PENDING
                || (status == PaymentTransactionStatus.EXPIRED && "VNPAY".equals(notice.paymentMethod()))) {
            transaction.setStatus(PaymentTransactionStatus.FAILED);
            transaction.setFailureReason(notice.failureReason());
            markWebhookMeta(transaction, notice.eventKey());
            paymentTransactionRepository.save(transaction);
        } else {
            return Outcome.ALREADY_PROCESSED;
        }
        return Outcome.RECORDED;
    }

    private void recordGatewayPayment(PaymentTransaction transaction, String providerRef,
            LocalDateTime paidAt, String webhookEventKey) {
        boolean duplicate = hasOtherCollectedPayment(transaction);
        boolean sepay = SepayPaymentGateway.METHOD.equals(transaction.getPaymentMethod());
        String confirmationError = null;
        boolean paidAfterReservationExpiry = false;
        boolean superseded = false;
        if (!duplicate) {
            try {
                ensurePromotionUsageAvailable(transaction);
            } catch (BusinessException exception) {
                confirmationError = exception.getErrorCode().name();
            }
            if (paidAt != null && "VNPAY".equalsIgnoreCase(transaction.getPaymentMethod())) {
                BookingGrpcClient.BookingPaymentContext bookingContext = bookingGrpcClient
                        .getBookingPaymentContext(transaction.getBookingId());
                paidAfterReservationExpiry = vnpayPaymentGateway.isPaymentAfterReservationExpiry(
                        paidAt, bookingContext.reservedUntil());
            }
            if (sepay) {
                paidAfterReservationExpiry = !paidAt.isBefore(transaction.getExpiresAt())
                        || !LocalDateTime.now().isBefore(transaction.getExpiresAt().plusMinutes(1));
                superseded = paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(
                        transaction.getBookingId()).filter(latest -> !latest.getId().equals(transaction.getId()))
                        .isPresent();
            }
        }
        boolean refundRequired = duplicate || paidAfterReservationExpiry || superseded;
        String refundReason = duplicate
                ? "DUPLICATE_BOOKING_PAYMENT"
                : paidAfterReservationExpiry ? "PAYMENT_AFTER_RESERVATION_EXPIRY"
                : superseded ? "SUPERSEDED_PAYMENT_SESSION" : null;
        transaction.setStatus(refundRequired
                ? PaymentTransactionStatus.REFUND_PENDING
                : PaymentTransactionStatus.PAID);
        transaction.setPaidAt(paidAt);
        transaction.setProviderRef(providerRef);
        transaction.setFailureReason(sepay && refundRequired ? "SEPAY_REFUND_REQUIRES_MANUAL_REVIEW" : refundReason);
        if (refundRequired) {
            if (sepay) {
                transaction.setSepayUnappliedTransfer(true);
            }
            transaction.setRefundAmount(normalizeAmount(transaction.getAmount()));
            transaction.setRefundReason(refundReason);
        }
        markWebhookMeta(transaction, webhookEventKey);
        paymentTransactionRepository.save(transaction);
        // Giao dịch trùng hoặc thanh toán sau hạn không được dùng để xác nhận vé;
        // ghi job hoàn tiền cùng transaction để callback ACK nhanh và không mất job
        // nếu service dừng ngay sau khi ghi nhận khoản thanh toán.
        if (refundRequired && (!sepay || sepayPaymentGateway.canRefund())) {
            paymentRefundOutboxRepository.save(
                    new PaymentRefundOutboxEntry(transaction, refundReason, Instant.now()));
        } else if (!refundRequired) {
            enqueuePaymentSucceeded(transaction, confirmationError);
            enqueuePaymentSettlement(transaction, "webhook");
        }
    }

    private void ensureBookable(BookingGrpcClient.BookingPaymentContext bookingContext) {
        if (bookingContext == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        if (bookingContext.reservedUntil() != null && !bookingContext.reservedUntil().isAfter(LocalDateTime.now())) {
            throw new BusinessException(ErrorCode.BOOKING_EXPIRED);
        }
        if ("EXPIRED".equalsIgnoreCase(bookingContext.bookingStatus())
                || "CANCELLED".equalsIgnoreCase(bookingContext.bookingStatus())) {
            throw new BusinessException(ErrorCode.BOOKING_EXPIRED);
        }
        if ("CONFIRMED".equalsIgnoreCase(bookingContext.bookingStatus())
                && !"PAID".equalsIgnoreCase(bookingContext.paymentStatus())) {
            throw new BusinessException(ErrorCode.PAYMENT_SESSION_STATUS_INVALID);
        }
    }

    private void ensureRequesterCanCreateSessionForBooking(UUID requesterUserId,
            String requesterRole,
            BookingGrpcClient.BookingPaymentContext bookingContext) {
        if (requesterUserId == null || bookingContext == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }

        String normalizedRole = normalizeRole(requesterRole);
        if (HeaderNames.ROLE_ADMIN.equals(normalizedRole)) {
            return;
        }

        if (HeaderNames.ROLE_CUSTOMER.equals(normalizedRole)) {
            ensureRequesterOwnsBooking(requesterUserId, bookingContext.userId());
            return;
        }

        if (HeaderNames.ROLE_STAFF.equals(normalizedRole) || HeaderNames.ROLE_MANAGER.equals(normalizedRole)) {
            if (bookingContext.cinemaId() == null) {
                throw new BusinessException(ErrorCode.FORBIDDEN);
            }
            List<UUID> accessibleCinemaIds = cinemaGrpcClient.getCinemasByUserId(requesterUserId, normalizedRole)
                    .stream()
                    .filter(cinema -> cinema != null && cinema.id() != null)
                    .map(CinemaGrpcClient.CinemaSummary::id)
                    .toList();
            if (!accessibleCinemaIds.contains(bookingContext.cinemaId())) {
                throw new BusinessException(ErrorCode.FORBIDDEN);
            }
            return;
        }

        throw new BusinessException(ErrorCode.FORBIDDEN);
    }

    private void ensureRequesterCanViewSession(PaymentTransaction transaction, UUID requesterUserId,
            String requesterRole) {
        if (transaction == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }

        String normalizedRole = normalizeRole(requesterRole);
        if (HeaderNames.ROLE_ADMIN.equals(normalizedRole)) {
            return;
        }

        if (HeaderNames.ROLE_CUSTOMER.equals(normalizedRole)) {
            ensureRequesterOwnsTransaction(transaction, requesterUserId);
            return;
        }

        if (HeaderNames.ROLE_STAFF.equals(normalizedRole) || HeaderNames.ROLE_MANAGER.equals(normalizedRole)) {
            ensureRequesterCanAccessCinemaScopedTransaction(transaction, requesterUserId, normalizedRole);
            return;
        }

        throw new BusinessException(ErrorCode.FORBIDDEN);
    }

    private PaymentSessionResponse toPaymentSessionResponse(PaymentTransaction transaction) {
        return paymentMapper.toPaymentSessionResponse(
                transaction,
                readCheckoutFields(transaction.getCheckoutPayloadJson()),
                extractCheckoutResponseField(transaction.getResponsePayloadJson(), "qrCodeUrl"));
    }

    private void ensureRequesterCanCompleteSession(PaymentTransaction transaction, UUID requesterUserId,
            String requesterRole) {
        if (transaction == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }

        String normalizedRole = normalizeRole(requesterRole);
        if (HeaderNames.ROLE_ADMIN.equals(normalizedRole)) {
            return;
        }

        if (HeaderNames.ROLE_STAFF.equals(normalizedRole) || HeaderNames.ROLE_MANAGER.equals(normalizedRole)) {
            ensureRequesterCanAccessCinemaScopedTransaction(transaction, requesterUserId, normalizedRole);
            return;
        }

        throw new BusinessException(ErrorCode.FORBIDDEN);
    }

    private void ensureRequesterCanAccessCinemaScopedTransaction(PaymentTransaction transaction,
            UUID requesterUserId,
            String normalizedRole) {
        if (requesterUserId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }

        UUID cinemaId = transaction.getCinemaId();
        if (cinemaId == null) {
            BookingGrpcClient.BookingPaymentContext bookingContext = bookingGrpcClient
                    .getBookingPaymentContext(transaction.getBookingId());
            if (bookingContext != null) {
                cinemaId = bookingContext.cinemaId();
            }
        }
        if (cinemaId == null) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }

        List<UUID> accessibleCinemaIds = cinemaGrpcClient.getCinemasByUserId(requesterUserId, normalizedRole)
                .stream()
                .filter(cinema -> cinema != null && cinema.id() != null)
                .map(CinemaGrpcClient.CinemaSummary::id)
                .toList();
        if (!accessibleCinemaIds.contains(cinemaId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
    }

    private boolean requiresTransactionOwnershipCheck(String requesterRole) {
        return HeaderNames.ROLE_CUSTOMER.equals(normalizeRole(requesterRole));
    }

    private void ensureRequesterOwnsBooking(UUID requesterUserId, UUID bookingUserId) {
        if (requesterUserId == null || bookingUserId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        if (!requesterUserId.equals(bookingUserId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
    }

    private void ensureRequesterOwnsTransaction(PaymentTransaction transaction, UUID requesterUserId) {
        if (requesterUserId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        if (transaction.getUserId() != null && !requesterUserId.equals(transaction.getUserId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }

        if (transaction.getUserId() == null) {
            BookingGrpcClient.BookingPaymentContext context = bookingGrpcClient
                    .getBookingPaymentContext(transaction.getBookingId());
            ensureRequesterOwnsBooking(requesterUserId, context.userId());
        }
    }

    private String normalizeRole(String role) {
        return StringUtils.hasText(role) ? role.trim().toUpperCase(Locale.ROOT) : "";
    }

    private long normalizeLongValue(Long value) {
        return value == null || value < 0 ? 0L : value;
    }

    private long normalizeRequestedLoyaltyPoints(Long value) {
        if (value == null) {
            return 0L;
        }
        if (value < 0) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        return value;
    }

    private void validateRequestedLoyaltyPointsUnit(Long value) {
        long normalizedValue = normalizeRequestedLoyaltyPoints(value);
        if (normalizedValue <= 0) {
            return;
        }
        if (normalizedValue % 1000L != 0L) {
            log.warn(
                    "PAYMENT_SESSION_CREATE_REJECTED reason=loyalty_points_unit_invalid loyaltyPointsUsed={} unit={}",
                    normalizedValue,
                    1000L);
            throw new BusinessException(ErrorCode.LOYALTY_POINTS_UNIT_INVALID);
        }
    }

    private boolean isReusable(PaymentTransaction latest, BookingGrpcClient.BookingPaymentContext bookingContext,
            String paymentMethod) {
        boolean sameGateway = paymentMethod.equalsIgnoreCase(latest.getPaymentMethod());
        if (latest.getStatus() == PaymentTransactionStatus.PENDING) {
            return sameGateway
                    && latest.getExpiresAt() != null
                    && latest.getExpiresAt().isAfter(LocalDateTime.now());
        }
        if (latest.getStatus() == PaymentTransactionStatus.PAID) {
            return true;
        }
        return latest.getStatus() == PaymentTransactionStatus.EXPIRED
                && sameGateway
                && bookingContext.reservedUntil() != null
                && bookingContext.reservedUntil().isAfter(LocalDateTime.now());
    }

    private boolean canReuseLatestTransaction(PaymentTransaction latest,
            UUID requestedPromotionId,
            String requestedPromotionCode,
            long requestedLoyaltyPointsUsed) {
        String latestPromotionCode = normalizePromotionCode(latest.getPromotionCode());
        String normalizedRequestedPromotionCode = normalizePromotionCode(requestedPromotionCode);
        long latestLoyaltyPointsUsed = normalizeLongValue(latest.getLoyaltyPointsUsed());
        if (latestLoyaltyPointsUsed != requestedLoyaltyPointsUsed) {
            return false;
        }
        if (requestedPromotionId != null) {
            UUID latestPromotionId = paymentTransactionPromotionRepository
                    .findAllByPaymentTransactionIdOrderByApplyOrderAsc(latest.getId())
                    .stream()
                    .map(PaymentTransactionPromotion::getPromotionId)
                    .filter(java.util.Objects::nonNull)
                    .findFirst()
                    .orElse(null);
            if (latestPromotionId != null) {
                return requestedPromotionId.equals(latestPromotionId);
            }
            return promotionRepository.findById(requestedPromotionId)
                    .filter(promotion -> !Boolean.TRUE.equals(promotion.getIsDeleted()))
                    .map(Promotion::getCode)
                    .map(this::normalizePromotionCode)
                    .map(latestPromotionCode::equals)
                    .orElse(false);
        }
        if (!StringUtils.hasText(normalizedRequestedPromotionCode)) {
            return true;
        }
        return normalizedRequestedPromotionCode.equals(latestPromotionCode);
    }

    private void applyLoyaltyPointsIfNeeded(PaymentTransaction transaction, long requestedLoyaltyPointsUsed) {
        if (transaction == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }

        long normalizedRequestedPoints = normalizeRequestedLoyaltyPoints(requestedLoyaltyPointsUsed);
        BigDecimal normalizedAmount = normalizeAmount(transaction.getAmount());
        if (transaction.getUserId() == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }

        UserGrpcClient.UserBasicInfo user = userGrpcClient.getUserBasicById(transaction.getUserId());
        applyCustomerRankSnapshot(transaction, user);
        if (normalizedRequestedPoints <= 0) {
            transaction.setLoyaltyPointsUsed(0L);
            transaction.setLoyaltyPointsEarned(calculateEarnedLoyaltyPoints(normalizedAmount, user));
            return;
        }

        long availablePoints = normalizeLongValue(user.loyaltyPoints());
        if (normalizedRequestedPoints > availablePoints) {
            throw new BusinessException(ErrorCode.LOYALTY_POINTS_INSUFFICIENT);
        }

        long maxRedeemablePoints = normalizedAmount.longValueExact();
        long appliedPoints = Math.min(normalizedRequestedPoints, maxRedeemablePoints);
        BigDecimal payableAmount = normalizedAmount.subtract(
                BigDecimal.valueOf(appliedPoints));
        transaction.setLoyaltyPointsUsed(appliedPoints);
        transaction.setAmount(normalizeAmount(payableAmount));
        transaction.setLoyaltyPointsEarned(calculateEarnedLoyaltyPoints(payableAmount, user));
    }

    private boolean hasOtherCollectedPayment(PaymentTransaction transaction) {
        return paymentTransactionRepository.existsByBookingIdAndIdNotAndStatusIn(
                transaction.getBookingId(), transaction.getId(),
                EnumSet.of(PaymentTransactionStatus.PAID, PaymentTransactionStatus.REFUND_PENDING));
    }

    private void enqueuePaymentSucceeded(PaymentTransaction transaction, String confirmationError) {
        var event = new PaymentSucceededEvent(
                transaction.getId(), transaction.getBookingId(), transaction.getShowtimeId(),
                normalizeAmount(transaction.getAmount()),
                normalizeLongValue(transaction.getLoyaltyPointsUsed()),
                normalizeLongValue(transaction.getLoyaltyPointsEarned()),
                transaction.getPaidAt(), confirmationError);
        paymentSucceededOutboxRepository.save(new PaymentSucceededOutboxEntry(event, Instant.now()));
    }

    private void enqueuePaymentSettlement(PaymentTransaction transaction, String source) {
        if (transaction == null) {
            return;
        }
        paymentCustomerRankSettlementOutboxService.enqueueIfNeeded(
                transaction,
                normalizeAmount(transaction.getAmount()),
                "PAID",
                source);
    }

    private void enqueueRefundSettlement(PaymentTransaction transaction, String source) {
        if (transaction == null || Boolean.TRUE.equals(transaction.getSepayUnappliedTransfer())) {
            return;
        }
        BigDecimal refundAmount = normalizeAmount(
                transaction.getRefundAmount() == null ? transaction.getAmount() : transaction.getRefundAmount());
        paymentCustomerRankSettlementOutboxService.enqueueIfNeeded(
                transaction,
                refundAmount.negate(),
                "REFUNDED",
                source);
    }

    private void validateRequestedLoyaltyPoints(UUID userId, Long requestedLoyaltyPointsUsed) {
        long normalizedRequestedPoints = normalizeRequestedLoyaltyPoints(requestedLoyaltyPointsUsed);
        if (normalizedRequestedPoints <= 0) {
            return;
        }

        if (userId == null) {
            log.warn(
                    "PAYMENT_SESSION_CREATE_REJECTED reason=unauthorized_loyalty_validation loyaltyPointsUsed={}",
                    normalizedRequestedPoints);
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }

        UserGrpcClient.UserBasicInfo user = userGrpcClient.getUserBasicById(userId);
        long availablePoints = normalizeLongValue(user.loyaltyPoints());
        if (normalizedRequestedPoints > availablePoints) {
            log.warn(
                    "PAYMENT_SESSION_CREATE_REJECTED reason=loyalty_points_insufficient requesterUserId={} requestedPoints={} availablePoints={}",
                    userId,
                    normalizedRequestedPoints,
                    availablePoints);
            throw new BusinessException(ErrorCode.LOYALTY_POINTS_INSUFFICIENT);
        }
    }

    private long calculateEarnedLoyaltyPoints(BigDecimal amount, UserGrpcClient.UserBasicInfo user) {
        BigDecimal normalizedAmount = normalizeAmount(amount);
        BigDecimal earningAmountUnit = user == null
                ? LOYALTY_POINT_VALUE
                : normalizePositiveAmount(user.earningAmountUnit(), LOYALTY_POINT_VALUE);
        BigDecimal earningPointsPerUnit = user == null
                ? BigDecimal.ONE
                : normalizePositiveAmount(user.earningPointsPerUnit(), BigDecimal.ONE);
        return normalizedAmount
                .divide(earningAmountUnit, 8, RoundingMode.CEILING)
                .multiply(earningPointsPerUnit)
                .setScale(0, RoundingMode.CEILING)
                .longValueExact();
    }

    private void applyCustomerRankSnapshot(PaymentTransaction transaction, UserGrpcClient.UserBasicInfo user) {
        if (transaction == null || user == null) {
            return;
        }
        transaction.setCustomerRankCode(normalizeStringValue(user.customerRankCode()));
        transaction.setCustomerRankName(normalizeStringValue(user.customerRankName()));
        transaction.setEarningAmountUnit(normalizePositiveAmount(user.earningAmountUnit(), LOYALTY_POINT_VALUE));
        transaction.setEarningPointsPerUnit(normalizePositiveAmount(user.earningPointsPerUnit(), BigDecimal.ONE));
    }

    private void ensurePromotionUsageAvailable(PaymentTransaction transaction) {
        if (transaction == null || transaction.getId() == null || transaction.getUserId() == null) {
            return;
        }

        List<PaymentTransactionPromotion> snapshots = paymentTransactionPromotionRepository
                .findAllByPaymentTransactionIdOrderByApplyOrderAsc(transaction.getId());
        if (snapshots == null || snapshots.isEmpty()) {
            return;
        }

        for (PaymentTransactionPromotion snapshot : snapshots) {
            if (snapshot == null || snapshot.getPromotionId() == null) {
                continue;
            }

            Promotion promotion = promotionRepository.findByIdForUpdate(snapshot.getPromotionId())
                    .orElseThrow(() -> new BusinessException(ErrorCode.PROMOTION_NOT_AVAILABLE));
            if (Boolean.TRUE.equals(promotion.getIsDeleted())) {
                throw new BusinessException(ErrorCode.PROMOTION_NOT_AVAILABLE);
            }
            if (paymentTransactionPromotionRepository.existsReachedPaidUsageByPromotionIdAndUserId(
                    promotion.getId(),
                    transaction.getUserId())) {
                throw new BusinessException(ErrorCode.PROMOTION_USER_USAGE_LIMIT_REACHED);
            }
            if (promotion.getMaxUsageCount() != null) {
                long usedCount = paymentTransactionPromotionRepository
                        .countReachedPaidUsageByPromotionId(promotion.getId());
                if (usedCount >= promotion.getMaxUsageCount()) {
                    throw new BusinessException(ErrorCode.PROMOTION_GLOBAL_USAGE_LIMIT_REACHED);
                }
            }
        }
    }

    private BigDecimal normalizePositiveAmount(BigDecimal value, BigDecimal fallback) {
        if (value == null || value.compareTo(BigDecimal.ZERO) <= 0) {
            return fallback;
        }
        return value;
    }

    private List<PromotionQuote> applyPromotionIfNeeded(PaymentTransaction transaction,
            UUID requestedPromotionId,
            String requestedPromotionCode,
            BookingGrpcClient.BookingPaymentContext bookingContext,
            UUID requesterUserId) {
        if (requestedPromotionId == null && !StringUtils.hasText(requestedPromotionCode)) {
            transaction.setPromotionCode(null);
            transaction.setPromotionName(null);
            transaction.setPromotionDiscountAmount(ZERO);
            return List.of();
        }

        BigDecimal baseAmount = normalizeAmount(bookingContext.finalAmount());
        PromotionQuote quote = promotionEngine.resolvePromotionForCheckout(
                requestedPromotionId,
                requestedPromotionCode,
                baseAmount,
                bookingContext,
                bookingContext.userId());
        List<PromotionQuote> appliedPromotions = List.of(quote);
        transaction.setPromotionCode(joinPromotionCodes(appliedPromotions));
        transaction.setPromotionName(joinPromotionNames(appliedPromotions));
        transaction.setPromotionDiscountAmount(sumPromotionDiscountQuotes(appliedPromotions));
        transaction.setAmount(normalizeAmount(baseAmount.subtract(transaction.getPromotionDiscountAmount())));
        return appliedPromotions;
    }

    private void syncBookingPromotionSnapshot(BookingGrpcClient.BookingPaymentContext bookingContext,
            PaymentTransaction transaction,
            List<PromotionQuote> appliedPromotions,
            BigDecimal payableAmount) {
        if (bookingContext == null || transaction == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }
        UUID promotionId = resolvePromotionIdForSnapshot(transaction, appliedPromotions);
        bookingGrpcClient.upsertBookingPromotionSnapshot(
                bookingContext.bookingId(),
                promotionId,
                transaction.getPromotionCode(),
                transaction.getPromotionName(),
                normalizeAmount(transaction.getPromotionDiscountAmount()),
                normalizeAmount(payableAmount),
                transaction.getLoyaltyPointsUsed(),
                transaction.getLoyaltyPointsEarned());
    }

    private BigDecimal resolveSnapshotPayableAmount(PaymentTransaction transaction) {
        if (transaction == null) {
            return ZERO;
        }
        return normalizeAmount(transaction.getAmount());
    }

    private UUID resolvePromotionIdForSnapshot(PaymentTransaction transaction, List<PromotionQuote> appliedPromotions) {
        if (appliedPromotions != null) {
            return appliedPromotions.stream()
                    .filter(quote -> quote != null && StringUtils.hasText(quote.promotionCode()))
                    .map(PromotionQuote::promotionId)
                    .filter(id -> id != null)
                    .findFirst()
                    .orElse(null);
        }
        List<PaymentTransactionPromotion> snapshots = paymentTransactionPromotionRepository
                .findAllByPaymentTransactionIdOrderByApplyOrderAsc(transaction.getId());
        return snapshots.stream()
                .map(PaymentTransactionPromotion::getPromotionId)
                .filter(id -> id != null)
                .findFirst()
                .orElse(null);
    }

    private void savePromotionSnapshots(PaymentTransaction transaction, List<PromotionQuote> appliedPromotions) {
        if (transaction == null || transaction.getId() == null || appliedPromotions == null
                || appliedPromotions.isEmpty()) {
            return;
        }

        List<PaymentTransactionPromotion> snapshots = new ArrayList<>();
        int applyOrder = 1;
        for (PromotionQuote quote : appliedPromotions) {
            if (quote == null || !StringUtils.hasText(quote.promotionCode())) {
                continue;
            }
            PaymentTransactionPromotion snapshot = new PaymentTransactionPromotion();
            snapshot.setPaymentTransactionId(transaction.getId());
            snapshot.setPromotionId(quote.promotionId());
            snapshot.setPromotionCode(normalizeStringValue(quote.promotionCode()));
            snapshot.setPromotionName(normalizeStringValue(quote.promotionName()));
            snapshot.setDiscountAmount(normalizeAmount(quote.discountAmount()));
            snapshot.setApplyOrder(applyOrder++);
            snapshots.add(snapshot);
        }

        if (!snapshots.isEmpty()) {
            paymentTransactionPromotionRepository.saveAll(snapshots);
        }
    }

    private String joinPromotionCodes(List<PromotionQuote> appliedPromotions) {
        if (appliedPromotions == null || appliedPromotions.isEmpty()) {
            return null;
        }
        return appliedPromotions.stream()
                .map(PromotionQuote::promotionCode)
                .filter(StringUtils::hasText)
                .map(PaymentSessionServiceImpl::normalizeStringValue)
                .collect(Collectors.joining(", "));
    }

    private String joinPromotionNames(List<PromotionQuote> appliedPromotions) {
        if (appliedPromotions == null || appliedPromotions.isEmpty()) {
            return null;
        }
        return appliedPromotions.stream()
                .map(PromotionQuote::promotionName)
                .filter(StringUtils::hasText)
                .map(PaymentSessionServiceImpl::normalizeStringValue)
                .collect(Collectors.joining(", "));
    }

    private BigDecimal sumPromotionDiscountQuotes(List<PromotionQuote> appliedPromotions) {
        if (appliedPromotions == null || appliedPromotions.isEmpty()) {
            return ZERO;
        }
        BigDecimal total = ZERO;
        for (PromotionQuote quote : appliedPromotions) {
            if (quote == null) {
                continue;
            }
            total = total.add(normalizeAmount(quote.discountAmount()));
        }
        return normalizeAmount(total);
    }

    private static void appendPromotionTokens(List<String> target, String value) {
        if (target == null || !StringUtils.hasText(value)) {
            return;
        }
        target.add(value.trim());
    }

    private static String joinPromotionTokens(List<String> values) {
        if (values == null || values.isEmpty()) {
            return "";
        }
        return values.stream()
                .filter(StringUtils::hasText)
                .map(String::trim)
                .collect(Collectors.joining(", "));
    }

    private static String normalizeStringValue(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        return value.trim();
    }

    private Map<String, String> readCheckoutFields(String json) {
        if (!StringUtils.hasText(json)) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<LinkedHashMap<String, String>>() {
            });
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private String extractCheckoutResponseField(String responseJson, String fieldName) {
        if (!StringUtils.hasText(responseJson) || !StringUtils.hasText(fieldName)) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(responseJson);
            JsonNode value = root.path(fieldName);
            if (value.isMissingNode() || value.isNull()) {
                return null;
            }
            return value.isTextual() ? value.asText() : value.toString();
        } catch (Exception ex) {
            return null;
        }
    }

    private BigDecimal normalizeAmount(BigDecimal amount) {
        if (amount == null) {
            return ZERO;
        }
        return amount.setScale(0, RoundingMode.HALF_UP);
    }

    private boolean isDuplicateWebhook(PaymentTransaction transaction, String webhookEventKey) {
        return StringUtils.hasText(webhookEventKey)
                && StringUtils.hasText(transaction.getWebhookEventKey())
                && webhookEventKey.equals(transaction.getWebhookEventKey());
    }

    private void markWebhookMeta(PaymentTransaction transaction, String webhookEventKey) {
        transaction.setWebhookEventKey(webhookEventKey);
        transaction.setLastWebhookAt(LocalDateTime.now());
    }

    private String normalizePromotionCode(String code) {
        if (!StringUtils.hasText(code)) {
            return "";
        }
        return code.trim().toUpperCase(Locale.ROOT);
    }

    private void validateRevenueReportRequest(CinemaRevenueReportRequest request) {
        if (request == null || request.getPageRequest() == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }
        DateRange dateRange = request.getDateRange();
        if (dateRange != null
                && dateRange.getFrom() != null
                && dateRange.getTo() != null
                && dateRange.getTo().isBefore(dateRange.getFrom())) {
            throw new BusinessException(ErrorCode.INVALID_DATE_RANGE);
        }
    }

    private CinemaRevenueReportResponse buildCinemaRevenueReport(
            List<CinemaGrpcClient.CinemaSummary> cinemas,
            CinemaRevenueReportRequest request) {
        DateRange dateRange = request.getDateRange();
        LocalDateTime from = dateRange == null ? null : dateRange.getFrom();
        LocalDateTime to = dateRange == null ? null : dateRange.getTo();
        PageRequest<CinemaRevenueField> pageRequest = request.getPageRequest();
        List<CinemaRevenueItemResponse> filteredItems = loadCinemaRevenueItems(cinemas, request);
        int page = pageRequest.getPageOrDefault();
        int size = pageRequest.getSizeOrDefault();
        long totalElements = filteredItems.size();
        int totalPages = totalElements == 0 ? 0 : (int) Math.ceil((double) totalElements / size);
        List<CinemaRevenueItemResponse> pageItems = paginate(filteredItems, page, size);

        return CinemaRevenueReportResponse.builder()
                .from(from)
                .to(to)
                .generatedAt(LocalDateTime.now())
                .currentPage(page)
                .totalPages(totalPages)
                .totalElements(totalElements)
                .size(size)
                .hasNext(page < totalPages)
                .hasPrevious(page > 1)
                .items(pageItems)
                .page(toSummary(pageItems))
                .total(toSummary(filteredItems))
                .build();
    }

    private List<CinemaRevenueItemResponse> loadCinemaRevenueItems(
            List<CinemaGrpcClient.CinemaSummary> cinemas,
            CinemaRevenueReportRequest request) {
        DateRange dateRange = request.getDateRange();
        LocalDateTime from = dateRange == null ? null : dateRange.getFrom();
        LocalDateTime to = dateRange == null ? null : dateRange.getTo();
        List<UUID> requestedCinemaIds = normalizeUuidList(request.getCinemaIds());
        List<UUID> requestedFilmIds = normalizeUuidList(request.getFilmIds());
        List<CinemaGrpcClient.CinemaSummary> scopeCinemas = resolveCinemaRevenueScope(cinemas, requestedCinemaIds);
        if (scopeCinemas.isEmpty()) {
            return List.of();
        }

        List<PaymentTransaction> revenueTransactions = paymentTransactionRepositoryImpl.findAllForRevenueReport(
                scopeCinemas.stream().map(CinemaGrpcClient.CinemaSummary::id).toList(),
                requestedFilmIds,
                from,
                to);
        List<UUID> transactionIds = revenueTransactions.stream()
                .map(PaymentTransaction::getId)
                .filter(java.util.Objects::nonNull)
                .toList();
        List<PaymentTransactionPromotion> promotionSnapshots = transactionIds.isEmpty()
                ? List.of()
                : paymentTransactionPromotionRepository.findAllByPaymentTransactionIdIn(
                        transactionIds,
                        org.springframework.data.domain.Sort.by(
                                org.springframework.data.domain.Sort.Order.asc("paymentTransactionId"),
                                org.springframework.data.domain.Sort.Order.asc("applyOrder"),
                                org.springframework.data.domain.Sort.Order.asc("timeCreated"),
                                org.springframework.data.domain.Sort.Order.asc("id")));
        return applyCinemaRevenuePageRequest(
                revenueReportSupport.aggregateCinemaRevenueItems(
                        scopeCinemas,
                        request,
                        revenueTransactions,
                        promotionSnapshots),
                request.getPageRequest());
    }

    private List<CinemaGrpcClient.CinemaSummary> resolveCinemaRevenueScope(
            List<CinemaGrpcClient.CinemaSummary> cinemas,
            List<UUID> requestedCinemaIds) {
        List<CinemaGrpcClient.CinemaSummary> scopeCinemas = cinemas == null ? List.of() : new ArrayList<>(cinemas);
        return scopeCinemas.stream()
                .filter(cinema -> cinema != null && cinema.id() != null)
                .filter(cinema -> requestedCinemaIds == null || requestedCinemaIds.contains(cinema.id()))
                .distinct()
                .toList();
    }

    private List<CinemaRevenueItemResponse> filterSelectedCinemaRevenueItems(
            List<CinemaRevenueItemResponse> items,
            List<UUID> selectedIds) {
        List<UUID> normalizedSelectedIds = normalizeUuidList(selectedIds);
        if (normalizedSelectedIds == null) {
            return items == null ? List.of() : new ArrayList<>(items);
        }
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        return items.stream()
                .filter(item -> item != null
                        && item.cinemaId() != null
                        && normalizedSelectedIds.contains(item.cinemaId()))
                .toList();
    }

    private void validateFilmRevenueReportRequest(FilmRevenueReportRequest request) {
        if (request == null || request.getPageRequest() == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }
        DateRange dateRange = request.getDateRange();
        if (dateRange != null
                && dateRange.getFrom() != null
                && dateRange.getTo() != null
                && dateRange.getTo().isBefore(dateRange.getFrom())) {
            throw new BusinessException(ErrorCode.INVALID_DATE_RANGE);
        }
    }

    private FilmRevenueReportResponse buildFilmRevenueReport(
            FilmRevenueReportRequest request,
            HttpServletRequest httpRequest) {
        String role = RequestAuthUtils.requireRoleHeader(httpRequest);
        List<UUID> scopeCinemaIds = resolveFilmRevenueCinemaScope(httpRequest, role, request.getCinemaIds());
        DateRange dateRange = request.getDateRange();
        LocalDateTime from = dateRange == null ? null : dateRange.getFrom();
        LocalDateTime to = dateRange == null ? null : dateRange.getTo();

        List<FilmRevenueItemResponse> allItems = loadFilmRevenueItems(request, scopeCinemaIds);
        List<FilmRevenueItemResponse> filteredItems = applyFilmRevenuePageRequest(
                allItems,
                request.getPageRequest());
        int page = request.getPageRequest().getPageOrDefault();
        int size = request.getPageRequest().getSizeOrDefault();
        long totalElements = filteredItems.size();
        int totalPages = totalElements == 0 ? 0 : (int) Math.ceil((double) totalElements / size);
        List<FilmRevenueItemResponse> pageItems = paginate(filteredItems, page, size);

        return FilmRevenueReportResponse.builder()
                .from(from)
                .to(to)
                .generatedAt(LocalDateTime.now())
                .currentPage(page)
                .totalPages(totalPages)
                .totalElements(totalElements)
                .size(size)
                .hasNext(page < totalPages)
                .hasPrevious(page > 1)
                .items(pageItems)
                .page(toFilmSummary(pageItems))
                .total(toFilmSummary(filteredItems))
                .build();
    }

    private List<FilmRevenueItemResponse> loadFilmRevenueItems(
            FilmRevenueReportRequest request,
            HttpServletRequest httpRequest) {
        String role = RequestAuthUtils.requireRoleHeader(httpRequest);
        List<UUID> scopeCinemaIds = resolveFilmRevenueCinemaScope(httpRequest, role, request.getCinemaIds());
        return loadFilmRevenueItems(request, scopeCinemaIds);
    }

    private List<FilmRevenueItemResponse> loadFilmRevenueItems(
            FilmRevenueReportRequest request,
            List<UUID> scopeCinemaIds) {
        DateRange dateRange = request.getDateRange();
        LocalDateTime from = dateRange == null ? null : dateRange.getFrom();
        LocalDateTime to = dateRange == null ? null : dateRange.getTo();
        List<UUID> requestedFilmIds = normalizeUuidList(request.getFilmIds());

        List<PaymentTransaction> revenueTransactions = paymentTransactionRepositoryImpl.findAllForRevenueReport(
                scopeCinemaIds,
                requestedFilmIds,
                from,
                to);
        Map<UUID, FilmMetadata> filmMetadataById = revenueTransactions.isEmpty()
                ? Map.of()
                : filmGrpcClient.getFilmMetadataByIds(
                        revenueTransactions.stream()
                                .map(PaymentTransaction::getFilmId)
                                .filter(java.util.Objects::nonNull)
                                .distinct()
                                .toList());
        return revenueReportSupport.aggregateFilmRevenueItems(revenueTransactions, filmMetadataById, request);
    }

    private List<FilmRevenueItemResponse> filterSelectedFilmRevenueItems(
            List<FilmRevenueItemResponse> items,
            List<UUID> selectedIds) {
        List<UUID> normalizedSelectedIds = normalizeUuidList(selectedIds);
        if (normalizedSelectedIds == null) {
            return items == null ? List.of() : new ArrayList<>(items);
        }
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        return items.stream()
                .filter(item -> item != null
                        && item.filmId() != null
                        && normalizedSelectedIds.contains(item.filmId()))
                .toList();
    }

    private List<UUID> resolveFilmRevenueCinemaScope(
            HttpServletRequest httpRequest,
            String role,
            List<UUID> requestedCinemaIds) {
        String normalizedRole = normalizeRole(role);
        List<UUID> accessibleCinemaIds;
        if (HeaderNames.ROLE_ADMIN.equals(normalizedRole)) {
            accessibleCinemaIds = cinemaGrpcClient.getAllActiveCinemas().stream()
                    .filter(cinema -> cinema != null && cinema.id() != null)
                    .map(CinemaGrpcClient.CinemaSummary::id)
                    .toList();
        } else if (HeaderNames.ROLE_MANAGER.equals(normalizedRole) || HeaderNames.ROLE_STAFF.equals(normalizedRole)) {
            UUID requesterUserId = RequestAuthUtils.requireUserId(httpRequest);
            accessibleCinemaIds = cinemaGrpcClient.getCinemasByUserId(requesterUserId, normalizedRole).stream()
                    .filter(cinema -> cinema != null && cinema.id() != null)
                    .map(CinemaGrpcClient.CinemaSummary::id)
                    .toList();
            if (accessibleCinemaIds.isEmpty()) {
                throw new BusinessException(ErrorCode.MANAGER_NOT_ASSIGNED_CINEMA);
            }
        } else {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }

        List<UUID> normalizedRequestedIds = normalizeUuidList(requestedCinemaIds);
        if (normalizedRequestedIds == null) {
            return accessibleCinemaIds;
        }
        return accessibleCinemaIds.stream()
                .filter(normalizedRequestedIds::contains)
                .distinct()
                .toList();
    }

    private List<FilmRevenueItemResponse> applyFilmRevenuePageRequest(
            List<FilmRevenueItemResponse> items,
            PageRequest<FilmRevenueField> request) {
        List<FilmRevenueItemResponse> filtered = filterFilmRevenueItems(items, request);
        filtered.sort(buildFilmRevenueComparator(request == null ? null : request.getSortBy()));
        return filtered;
    }

    private List<FilmRevenueItemResponse> filterFilmRevenueItems(
            List<FilmRevenueItemResponse> items,
            PageRequest<FilmRevenueField> request) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }

        List<FilmRevenueItemResponse> filtered = new ArrayList<>(items);
        if (request == null) {
            return filtered;
        }
        String keyword = request.getNormalizedKeyword();
        if (keyword != null) {
            filtered = filtered.stream()
                    .filter(item -> matchesKeyword(item, keyword))
                    .toList();
            filtered = new ArrayList<>(filtered);
        }

        List<FilterField<FilmRevenueField>> filters = request.getFilterBy();
        if (filters != null && !filters.isEmpty()) {
            filtered = filtered.stream()
                    .filter(item -> matchesAllFilters(item, filters))
                    .toList();
            filtered = new ArrayList<>(filtered);
        }

        return filtered;
    }

    private Comparator<FilmRevenueItemResponse> buildFilmRevenueComparator(
            List<SortField<FilmRevenueField>> sortFields) {
        Comparator<FilmRevenueItemResponse> defaultComparator = Comparator
                .comparing(FilmRevenueItemResponse::paidAmount, Comparator.nullsLast(Comparator.naturalOrder()))
                .reversed()
                .thenComparing(FilmRevenueItemResponse::filmName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
                .thenComparing(FilmRevenueItemResponse::filmId, Comparator.nullsLast(Comparator.naturalOrder()));

        if (sortFields == null || sortFields.isEmpty()) {
            return defaultComparator;
        }

        Comparator<FilmRevenueItemResponse> merged = null;
        for (SortField<FilmRevenueField> sort : sortFields) {
            if (sort == null || sort.getField() == null) {
                continue;
            }
            Comparator<FilmRevenueItemResponse> fieldComparator = (left, right) -> compareValues(
                    getFilmRevenueFieldValue(left, sort.getField()),
                    getFilmRevenueFieldValue(right, sort.getField()));
            if ("DESC".equalsIgnoreCase(FilmRevenueField.normalizeDirection(sort.getDirection()))) {
                fieldComparator = fieldComparator.reversed();
            }
            merged = merged == null ? fieldComparator : merged.thenComparing(fieldComparator);
        }
        return merged == null ? defaultComparator : merged.thenComparing(defaultComparator);
    }

    private boolean matchesKeyword(FilmRevenueItemResponse item, String keyword) {
        if (!StringUtils.hasText(keyword) || item == null) {
            return true;
        }
        return SearchTextUtils.containsIgnoreCase(item.filmName(), keyword)
                || SearchTextUtils.containsIgnoreCase(item.director(), keyword)
                || SearchTextUtils.containsIgnoreCase(item.filmId() == null ? null : item.filmId().toString(), keyword);
    }

    private boolean matchesAllFilters(
            FilmRevenueItemResponse item,
            List<FilterField<FilmRevenueField>> filters) {
        for (FilterField<FilmRevenueField> filter : filters) {
            if (!matchesFilter(item, filter)) {
                return false;
            }
        }
        return true;
    }

    private boolean matchesFilter(FilmRevenueItemResponse item, FilterField<FilmRevenueField> filter) {
        if (item == null || filter == null || filter.getField() == null || filter.getOperator() == null) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }

        String operator = filter.getOperator().trim().toUpperCase(Locale.ROOT);
        Object rawValue = filter.getValue();
        Object fieldValue = getFilmRevenueFieldValue(item, filter.getField());
        Class<?> dataType = filter.getField().getDataType();

        return switch (operator) {
            case "EQ" ->
                compareValues(fieldValue, FilmRevenueField.convertValue(String.valueOf(rawValue), dataType)) == 0;
            case "NEQ" ->
                compareValues(fieldValue, FilmRevenueField.convertValue(String.valueOf(rawValue), dataType)) != 0;
            case "LIKE" -> fieldValue instanceof String text
                    && SearchTextUtils.containsIgnoreCase(text, String.valueOf(rawValue));
            case "GTE" ->
                compareValues(fieldValue, FilmRevenueField.convertValue(String.valueOf(rawValue), dataType)) >= 0;
            case "LTE" ->
                compareValues(fieldValue, FilmRevenueField.convertValue(String.valueOf(rawValue), dataType)) <= 0;
            case "IN" -> matchesInValues(fieldValue, rawValue, dataType);
            case "BETWEEN" -> matchesBetweenValues(fieldValue, rawValue, dataType);
            default -> throw new BusinessException(ErrorCode.INVALID_INPUT);
        };
    }

    private Object getFilmRevenueFieldValue(FilmRevenueItemResponse item, FilmRevenueField field) {
        return switch (field) {
            case FILM_ID -> item.filmId();
            case FILM_NAME -> item.filmName();
            case DIRECTOR -> item.director();
            case CINEMA_COUNT -> item.cinemaCount();
            case TOTAL_TRANSACTIONS -> item.totalTransactions();
            case PAID_COUNT -> item.paidCount();
            case REFUNDED_COUNT -> item.refundedCount();
            case PAID_AMOUNT -> item.paidAmount();
        };
    }

    private FilmRevenueSummaryResponse toFilmSummary(List<FilmRevenueItemResponse> items) {
        if (items == null || items.isEmpty()) {
            return FilmRevenueSummaryResponse.builder()
                    .cinemaCount(0)
                    .totalTransactions(0)
                    .paidCount(0)
                    .refundedCount(0)
                    .paidAmount(ZERO)
                    .build();
        }

        long cinemaCount = 0;
        long totalTransactions = 0;
        long paidCount = 0;
        long refundedCount = 0;
        BigDecimal paidAmount = ZERO;

        for (FilmRevenueItemResponse item : items) {
            if (item == null) {
                continue;
            }
            cinemaCount += item.cinemaCount();
            totalTransactions += item.totalTransactions();
            paidCount += item.paidCount();
            refundedCount += item.refundedCount();
            paidAmount = paidAmount.add(normalizeAmount(item.paidAmount()));
        }

        return FilmRevenueSummaryResponse.builder()
                .cinemaCount(cinemaCount)
                .totalTransactions(totalTransactions)
                .paidCount(paidCount)
                .refundedCount(refundedCount)
                .paidAmount(normalizeAmount(paidAmount))
                .build();
    }

    private List<UUID> normalizeUuidList(Collection<UUID> values) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        List<UUID> normalized = values.stream()
                .filter(value -> value != null)
                .distinct()
                .toList();
        return normalized.isEmpty() ? null : normalized;
    }

    private List<CinemaRevenueItemResponse> applyCinemaRevenuePageRequest(
            List<CinemaRevenueItemResponse> items,
            PageRequest<CinemaRevenueField> request) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }

        List<CinemaRevenueItemResponse> filtered = new ArrayList<>(items);
        String keyword = request.getNormalizedKeyword();
        if (keyword != null) {
            filtered = filtered.stream()
                    .filter(item -> matchesKeyword(item, keyword))
                    .toList();
            filtered = new ArrayList<>(filtered);
        }

        List<FilterField<CinemaRevenueField>> filters = request.getFilterBy();
        if (filters != null && !filters.isEmpty()) {
            filtered = filtered.stream()
                    .filter(item -> matchesAllFilters(item, filters))
                    .toList();
            filtered = new ArrayList<>(filtered);
        }

        filtered.sort(buildCinemaRevenueComparator(request.getSortBy()));
        return filtered;
    }

    private Comparator<CinemaRevenueItemResponse> buildCinemaRevenueComparator(
            List<SortField<CinemaRevenueField>> sortFields) {
        Comparator<CinemaRevenueItemResponse> comparator = Comparator
                .comparing(CinemaRevenueItemResponse::cinemaName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
                .thenComparing(CinemaRevenueItemResponse::cinemaId, Comparator.nullsLast(Comparator.naturalOrder()));

        if (sortFields == null || sortFields.isEmpty()) {
            return comparator;
        }

        Comparator<CinemaRevenueItemResponse> merged = null;
        for (SortField<CinemaRevenueField> sort : sortFields) {
            if (sort == null || sort.getField() == null) {
                continue;
            }
            Comparator<CinemaRevenueItemResponse> fieldComparator = (left, right) -> compareValues(
                    getCinemaRevenueFieldValue(left, sort.getField()),
                    getCinemaRevenueFieldValue(right, sort.getField()));
            if ("DESC".equalsIgnoreCase(sort.getDirection())) {
                fieldComparator = fieldComparator.reversed();
            }
            merged = merged == null ? fieldComparator : merged.thenComparing(fieldComparator);
        }
        return merged == null ? comparator : merged;
    }

    private boolean matchesKeyword(CinemaRevenueItemResponse item, String keyword) {
        if (!StringUtils.hasText(keyword) || item == null) {
            return true;
        }
        return SearchTextUtils.containsIgnoreCase(item.cinemaName(), keyword)
                || SearchTextUtils.containsIgnoreCase(item.cinemaId() == null ? null : item.cinemaId().toString(),
                        keyword);
    }

    private boolean matchesAllFilters(
            CinemaRevenueItemResponse item,
            List<FilterField<CinemaRevenueField>> filters) {
        for (FilterField<CinemaRevenueField> filter : filters) {
            if (!matchesFilter(item, filter)) {
                return false;
            }
        }
        return true;
    }

    private boolean matchesFilter(CinemaRevenueItemResponse item, FilterField<CinemaRevenueField> filter) {
        if (item == null || filter == null || filter.getField() == null || filter.getOperator() == null) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }

        String operator = filter.getOperator().trim().toUpperCase(Locale.ROOT);
        Object rawValue = filter.getValue();
        Object fieldValue = getCinemaRevenueFieldValue(item, filter.getField());
        Class<?> dataType = filter.getField().getDataType();

        return switch (operator) {
            case "EQ" ->
                compareValues(fieldValue, CinemaRevenueField.convertValue(String.valueOf(rawValue), dataType)) == 0;
            case "NEQ" ->
                compareValues(fieldValue, CinemaRevenueField.convertValue(String.valueOf(rawValue), dataType)) != 0;
            case "LIKE" -> fieldValue instanceof String text
                    && SearchTextUtils.containsIgnoreCase(text, String.valueOf(rawValue));
            case "GTE" ->
                compareValues(fieldValue, CinemaRevenueField.convertValue(String.valueOf(rawValue), dataType)) >= 0;
            case "LTE" ->
                compareValues(fieldValue, CinemaRevenueField.convertValue(String.valueOf(rawValue), dataType)) <= 0;
            case "IN" -> matchesInValues(fieldValue, rawValue, dataType);
            case "BETWEEN" -> matchesBetweenValues(fieldValue, rawValue, dataType);
            default -> throw new BusinessException(ErrorCode.INVALID_INPUT);
        };
    }

    private boolean matchesInValues(Object fieldValue, Object rawValue, Class<?> dataType) {
        List<Comparable<?>> values = convertMultipleValues(rawValue, dataType);
        for (Comparable<?> value : values) {
            if (compareValues(fieldValue, value) == 0) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesBetweenValues(Object fieldValue, Object rawValue, Class<?> dataType) {
        List<Comparable<?>> values = convertMultipleValues(rawValue, dataType);
        if (values.size() != 2) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        Comparable<?> start = values.get(0);
        Comparable<?> end = values.get(1);
        if (compareValues(start, end) > 0) {
            Comparable<?> tmp = start;
            start = end;
            end = tmp;
        }
        return compareValues(fieldValue, start) >= 0 && compareValues(fieldValue, end) <= 0;
    }

    private List<Comparable<?>> convertMultipleValues(Object rawValue, Class<?> dataType) {
        if (rawValue == null) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }

        List<Comparable<?>> values = new ArrayList<>();
        if (rawValue instanceof Collection<?> collection) {
            for (Object item : collection) {
                values.add(CinemaRevenueField.convertValue(String.valueOf(item), dataType));
            }
            return values;
        }

        if (rawValue.getClass().isArray()) {
            int length = java.lang.reflect.Array.getLength(rawValue);
            for (int i = 0; i < length; i++) {
                values.add(CinemaRevenueField.convertValue(String.valueOf(java.lang.reflect.Array.get(rawValue, i)),
                        dataType));
            }
            return values;
        }

        String text = String.valueOf(rawValue).trim();
        if (text.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        for (String token : text.split(",")) {
            String value = token.trim();
            if (value.isEmpty()) {
                throw new BusinessException(ErrorCode.INVALID_INPUT);
            }
            values.add(CinemaRevenueField.convertValue(value, dataType));
        }
        return values;
    }

    private Object getCinemaRevenueFieldValue(CinemaRevenueItemResponse item, CinemaRevenueField field) {
        return switch (field) {
            case CINEMA_ID -> item.cinemaId();
            case CINEMA_NAME -> item.cinemaName();
            case TOTAL_TRANSACTIONS -> item.totalTransactions();
            case PENDING_COUNT -> item.pendingCount();
            case PAID_COUNT -> item.paidCount();
            case FAILED_COUNT -> item.failedCount();
            case EXPIRED_COUNT -> item.expiredCount();
            case REFUND_PENDING_COUNT -> item.refundPendingCount();
            case REFUNDED_COUNT -> item.refundedCount();
            case TICKET_SUBTOTAL_AMOUNT -> item.ticketSubtotalAmount();
            case PRODUCT_SUBTOTAL_AMOUNT -> item.productSubtotalAmount();
            case PROMOTION_CODE -> item.promotionCode();
            case PROMOTION_NAME -> item.promotionName();
            case PROMOTION_DISCOUNT_AMOUNT -> item.promotionDiscountAmount();
            case LOYALTY_POINTS_DISCOUNT_AMOUNT -> item.loyaltyPointsDiscountAmount();
            case PAID_AMOUNT -> item.paidAmount();
            case REFUNDED_AMOUNT -> item.refundedAmount();
            case GROSS_AMOUNT -> item.grossAmount();
            case NET_AMOUNT -> item.netAmount();
        };
    }

    private int compareValues(Object left, Object right) {
        if (left == null && right == null) {
            return 0;
        }
        if (left == null) {
            return -1;
        }
        if (right == null) {
            return 1;
        }
        if (left instanceof Number leftNumber && right instanceof Number rightNumber) {
            return new BigDecimal(leftNumber.toString()).compareTo(new BigDecimal(rightNumber.toString()));
        }
        if (left instanceof Comparable<?> comparableLeft && right instanceof Comparable<?>) {
            @SuppressWarnings("unchecked")
            Comparable<Object> typedLeft = (Comparable<Object>) comparableLeft;
            return typedLeft.compareTo(right);
        }
        return String.valueOf(left).compareTo(String.valueOf(right));
    }

    private <T> List<T> paginate(List<T> items, int page, int size) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        int fromIndex = Math.max(0, (page - 1) * size);
        if (fromIndex >= items.size()) {
            return List.of();
        }
        int toIndex = Math.min(items.size(), fromIndex + size);
        return new ArrayList<>(items.subList(fromIndex, toIndex));
    }

    private CinemaRevenueSummaryResponse toSummary(List<CinemaRevenueItemResponse> items) {
        if (items == null || items.isEmpty()) {
            return CinemaRevenueSummaryResponse.builder()
                    .totalTransactions(0)
                    .pendingCount(0)
                    .paidCount(0)
                    .failedCount(0)
                    .expiredCount(0)
                    .refundPendingCount(0)
                    .refundedCount(0)
                    .ticketSubtotalAmount(ZERO)
                    .productSubtotalAmount(ZERO)
                    .promotionCode("")
                    .promotionName("")
                    .promotionDiscountAmount(ZERO)
                    .loyaltyPointsDiscountAmount(ZERO)
                    .paidAmount(ZERO)
                    .refundedAmount(ZERO)
                    .grossAmount(ZERO)
                    .netAmount(ZERO)
                    .build();
        }

        long totalTransactions = 0;
        long pendingCount = 0;
        long paidCount = 0;
        long failedCount = 0;
        long expiredCount = 0;
        long refundPendingCount = 0;
        long refundedCount = 0;
        BigDecimal ticketSubtotalAmount = ZERO;
        BigDecimal productSubtotalAmount = ZERO;
        BigDecimal promotionDiscountAmount = ZERO;
        BigDecimal loyaltyPointsDiscountAmount = ZERO;
        BigDecimal paidAmount = ZERO;
        BigDecimal refundedAmount = ZERO;
        BigDecimal grossAmount = ZERO;
        BigDecimal netAmount = ZERO;
        List<String> promotionCodes = new ArrayList<>();
        List<String> promotionNames = new ArrayList<>();

        for (CinemaRevenueItemResponse item : items) {
            if (item == null) {
                continue;
            }
            totalTransactions += item.totalTransactions();
            pendingCount += item.pendingCount();
            paidCount += item.paidCount();
            failedCount += item.failedCount();
            expiredCount += item.expiredCount();
            refundPendingCount += item.refundPendingCount();
            refundedCount += item.refundedCount();
            ticketSubtotalAmount = ticketSubtotalAmount.add(normalizeAmount(item.ticketSubtotalAmount()));
            productSubtotalAmount = productSubtotalAmount.add(normalizeAmount(item.productSubtotalAmount()));
            appendPromotionTokens(promotionCodes, item.promotionCode());
            appendPromotionTokens(promotionNames, item.promotionName());
            promotionDiscountAmount = promotionDiscountAmount.add(normalizeAmount(item.promotionDiscountAmount()));
            loyaltyPointsDiscountAmount = loyaltyPointsDiscountAmount.add(
                    normalizeAmount(item.loyaltyPointsDiscountAmount()));
            paidAmount = paidAmount.add(normalizeAmount(item.paidAmount()));
            refundedAmount = refundedAmount.add(normalizeAmount(item.refundedAmount()));
            grossAmount = grossAmount.add(normalizeAmount(item.grossAmount()));
            netAmount = netAmount.add(normalizeAmount(item.netAmount()));
        }

        return CinemaRevenueSummaryResponse.builder()
                .totalTransactions(totalTransactions)
                .pendingCount(pendingCount)
                .paidCount(paidCount)
                .failedCount(failedCount)
                .expiredCount(expiredCount)
                .refundPendingCount(refundPendingCount)
                .refundedCount(refundedCount)
                .ticketSubtotalAmount(ticketSubtotalAmount)
                .productSubtotalAmount(productSubtotalAmount)
                .promotionCode(joinPromotionTokens(promotionCodes))
                .promotionName(joinPromotionTokens(promotionNames))
                .promotionDiscountAmount(promotionDiscountAmount)
                .loyaltyPointsDiscountAmount(loyaltyPointsDiscountAmount)
                .paidAmount(paidAmount)
                .refundedAmount(refundedAmount)
                .grossAmount(grossAmount)
                .netAmount(netAmount)
                .build();
    }

}
