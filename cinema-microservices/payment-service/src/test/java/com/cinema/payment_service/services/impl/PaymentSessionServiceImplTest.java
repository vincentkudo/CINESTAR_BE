package com.cinema.payment_service.services.impl;

import com.cinema.payment_service.config.MomoGatewayProperties;
import com.cinema.payment_service.dto.request.CinemaRevenueField;
import com.cinema.payment_service.dto.request.CinemaRevenueReportRequest;
import com.cinema.payment_service.dto.request.CreatePaymentSessionRequest;
import com.cinema.payment_service.dto.request.FilmRevenueField;
import com.cinema.payment_service.dto.request.FilmRevenueReportRequest;
import com.cinema.payment_service.dto.momo.MomoIpnRequest;
import com.cinema.payment_service.dto.response.CinemaRevenueReportResponse;
import com.cinema.payment_service.dto.response.FilmRevenueReportResponse;
import com.cinema.Enum.SuccessMessage;
import com.cinema.exception.BusinessException;
import com.cinema.exception.ErrorCode;
import com.cinema.payment_service.dto.response.PaymentSessionResponse;
import com.cinema.payment_service.dto.response.CheckoutResponse;
import com.cinema.payment_service.dto.response.PromotionSelectionResponse;
import com.cinema.payment_service.entity.PaymentTransaction;
import com.cinema.payment_service.entity.PaymentTransactionPromotion;
import com.cinema.payment_service.entity.Promotion;
import com.cinema.payment_service.enums.PaymentTransactionStatus;
import com.cinema.payment_service.enums.PromotionDiscountType;
import com.cinema.payment_service.enums.PromotionStatus;
import com.cinema.payment_service.grpc.BookingGrpcClient;
import com.cinema.payment_service.grpc.CinemaGrpcClient;
import com.cinema.payment_service.grpc.FilmGrpcClient;
import com.cinema.payment_service.grpc.FilmMetadata;
import com.cinema.payment_service.grpc.UserGrpcClient;
import com.cinema.payment_service.mapper.PaymentMapper;
import com.cinema.payment_service.repository.PromotionRepository;
import com.cinema.payment_service.repository.PaymentTransactionRepository;
import com.cinema.payment_service.repository.PaymentTransactionRepositoryImpl;
import com.cinema.payment_service.repository.PaymentTransactionPromotionRepository;
import com.cinema.payment_service.services.PaymentSessionService;
import com.cinema.payment_service.services.PaymentCustomerRankSettlementOutboxService;
import com.cinema.payment_service.services.PaymentLoyaltyOutboxService;
import com.cinema.payment_service.support.VnpayPaymentGateway;
import com.cinema.payment_service.vnpay.VnpayReconciliationRepository;
import com.cinema.payment_service.support.MomoPaymentGateway;
import com.cinema.payment_service.messaging.PaymentSucceededOutboxRepository;
import com.cinema.payment_service.support.PromotionEngine;
import com.cinema.payment_service.support.PromotionQuote;
import com.cinema.payment_service.support.RevenueReportSupport;
import com.cinema.payment_service.vnpay.VnpayRefundOutboxEntry;
import com.cinema.payment_service.vnpay.VnpayRefundOutboxRepository;
import com.cinema.dto.request.DateRange;
import com.cinema.dto.request.FilterField;
import com.cinema.dto.request.PageRequest;
import com.cinema.dto.request.SortField;
import com.cinema.dto.response.ActionMessageResponse;
import com.cinema.http.HeaderNames;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mapstruct.factory.Mappers;

import java.math.BigDecimal;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentSessionServiceImplTest {

    @Mock
    private VnpayPaymentGateway vnpayPaymentGateway;



    @Mock
    private PaymentSucceededOutboxRepository paymentSucceededOutboxRepository;

    @Test
    void vnpayIpnShouldQueueConfirmationOnlyOnceWithoutBrowserReturn() {
        String reference = "PAY-" + UUID.randomUUID();
        PaymentTransaction transaction = buildPendingTransaction(reference, BigDecimal.valueOf(200000));
        transaction.setPaymentMethod("VNPAY");
        Map<String, String> fields = Map.of(
                "vnp_TxnRef", reference, "vnp_Amount", "20000000",
                "vnp_ResponseCode", "00", "vnp_TransactionStatus", "00",
                "vnp_TransactionNo", "123456789", "vnp_PayDate", "20261211123456");
        when(vnpayPaymentGateway.verifyNotification(fields)).thenReturn(true);
        when(paymentTransactionRepository.findBookingIdByOrderInvoiceNumber(reference))
                .thenReturn(Optional.of(transaction.getBookingId()));
        when(paymentTransactionRepository.findLockedByOrderInvoiceNumber(reference))
                .thenReturn(Optional.of(transaction));
        when(bookingGrpcClient.getBookingPaymentContext(transaction.getBookingId()))
                .thenReturn(buildBookingContext(transaction.getBookingId(), transaction.getCinemaId(),
                        transaction.getUserId(), "RESERVED", "UNPAID", LocalDateTime.now().plusMinutes(5)));
        when(vnpayPaymentGateway.isPaymentAfterReservationExpiry(any(), any())).thenCallRealMethod();

        assertEquals("00", paymentSessionService.handleVnpayIpn(fields).get("RspCode"));
        assertEquals("02", paymentSessionService.handleVnpayIpn(fields).get("RspCode"));
        assertEquals(PaymentTransactionStatus.PAID, transaction.getStatus());
        assertEquals("123456789", transaction.getProviderRef());
        verify(paymentSucceededOutboxRepository, times(1)).save(any());
    }

    @Test
    void lateVnpayPaymentShouldQueueRefundAndKeepRefundPendingUntilProviderConfirms() {
        String reference = "PAY-" + UUID.randomUUID();
        PaymentTransaction transaction = buildPendingTransaction(reference, BigDecimal.valueOf(200000));
        transaction.setPaymentMethod("VNPAY");
        LocalDateTime paidAt = LocalDateTime.now();
        String payDate = paidAt.format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        Map<String, String> fields = Map.of(
                "vnp_TxnRef", reference, "vnp_Amount", "20000000",
                "vnp_ResponseCode", "00", "vnp_TransactionStatus", "00",
                "vnp_TransactionNo", "123456789", "vnp_PayDate", payDate);
        when(vnpayPaymentGateway.verifyNotification(fields)).thenReturn(true);
        when(paymentTransactionRepository.findBookingIdByOrderInvoiceNumber(reference))
                .thenReturn(Optional.of(transaction.getBookingId()));
        when(paymentTransactionRepository.findLockedByOrderInvoiceNumber(reference))
                .thenReturn(Optional.of(transaction));
        when(bookingGrpcClient.getBookingPaymentContext(transaction.getBookingId()))
                .thenReturn(buildBookingContext(transaction.getBookingId(), transaction.getCinemaId(),
                        transaction.getUserId(), "EXPIRED", "UNPAID", paidAt.minusSeconds(1)));
        when(vnpayPaymentGateway.isPaymentAfterReservationExpiry(any(), any())).thenCallRealMethod();

        assertEquals("00", paymentSessionService.handleVnpayIpn(fields).get("RspCode"));
        assertEquals(PaymentTransactionStatus.REFUND_PENDING, transaction.getStatus());
        assertEquals("PAYMENT_AFTER_RESERVATION_EXPIRY", transaction.getRefundReason());
        verify(vnpayRefundOutboxRepository).save(any(VnpayRefundOutboxEntry.class));
        verify(vnpayPaymentGateway, never()).refund(any(), any(), any(), any());
        verifyNoInteractions(paymentSucceededOutboxRepository);
    }

    @Test
    void vnpayIpnShouldRejectUnsignedRequestBeforeLookingUpOrder() {
        assertEquals("97", paymentSessionService.handleVnpayIpn(Map.of()).get("RspCode"));
        verifyNoInteractions(paymentTransactionRepository, paymentSucceededOutboxRepository);
    }

    @Mock
    private PaymentTransactionRepository paymentTransactionRepository;

    @Mock
    private VnpayRefundOutboxRepository vnpayRefundOutboxRepository;

    @Mock
    private PaymentTransactionRepositoryImpl paymentTransactionRepositoryImpl;

    @Mock
    private PaymentTransactionPromotionRepository paymentTransactionPromotionRepository;

    @Mock
    private PromotionRepository promotionRepository;

    @Mock
    private BookingGrpcClient bookingGrpcClient;

    @Mock
    private CinemaGrpcClient cinemaGrpcClient;

    @Mock
    private FilmGrpcClient filmGrpcClient;

    @Mock
    private UserGrpcClient userGrpcClient;

    @Mock
    private MomoGatewayProperties momoGatewayProperties;

    @Mock
    private MomoPaymentGateway momoPaymentGateway;


    @Mock
    private PromotionEngine promotionEngine;

    @Mock
    private PaymentLoyaltyOutboxService paymentLoyaltyOutboxService;

    @Mock
    private PaymentCustomerRankSettlementOutboxService paymentCustomerRankSettlementOutboxService;

    @Spy
    private PaymentMapper paymentMapper = Mappers.getMapper(PaymentMapper.class);

    @Spy
    private RevenueReportSupport revenueReportSupport = new RevenueReportSupport();

    @Mock
    private HttpServletRequest httpRequest;

    @Spy
    private com.fasterxml.jackson.databind.ObjectMapper objectMapper = new com.fasterxml.jackson.databind.ObjectMapper();

    @InjectMocks
    private PaymentSessionServiceImpl paymentSessionService;

    @BeforeEach
    void setUpUserRankDefaults() {
        var vnpayAdapter = new VnpayPaymentGateway(java.net.URI.create("https://sandbox.vnpayment.vn/paymentv2/vpcpay.html"),
                "TEST", "test-secret", java.net.URI.create("https://example.test/booking/result"), org.mockito.Mockito.mock(VnpayReconciliationRepository.class));
        lenient().when(vnpayPaymentGateway.decodeNotification(any()))
                .thenAnswer(invocation -> vnpayAdapter.decodeNotification(invocation.getArgument(0)));
        lenient().when(vnpayPaymentGateway.acknowledge(any()))
                .thenAnswer(invocation -> vnpayAdapter.acknowledge(invocation.getArgument(0)));
        lenient().when(momoPaymentGateway.decodeNotification(any()))
                .thenAnswer(invocation -> new MomoPaymentGateway(momoGatewayProperties, null)
                        .decodeNotification(invocation.getArgument(0)));
        lenient().when(momoPaymentGateway.verifyNotification(any()))
                .thenAnswer(invocation -> new MomoPaymentGateway(momoGatewayProperties, null)
                        .verifyNotification(invocation.getArgument(0)));
        lenient().when(vnpayPaymentGateway.paymentMethod()).thenReturn("VNPAY");
        lenient().when(userGrpcClient.getUserBasicById(any(UUID.class)))
                .thenAnswer(invocation -> defaultUserBasicInfo(invocation.getArgument(0)));
    }

    @Test
    void momoGatewayVerifiesNotificationWithItsOwnProperties() {
        when(momoGatewayProperties.getAccessKey()).thenReturn("access-key");
        when(momoGatewayProperties.getSecretKey()).thenReturn("secret-key");
        var gateway = new MomoPaymentGateway(momoGatewayProperties, null);
        var callback = buildSignedMomoRequest("PAY-TEST", 200000L, 0, "Successful.", 123456789L);
        assertTrue(gateway.verifyNotification(callback));
        assertTrue(!gateway.verifyNotification(null));
    }

    private UserGrpcClient.UserBasicInfo defaultUserBasicInfo(UUID userId) {
        return new UserGrpcClient.UserBasicInfo(
                userId,
                "Customer",
                50000L,
                BigDecimal.ZERO,
                "BRONZE",
                "Bronze",
                1,
                BigDecimal.valueOf(1000),
                BigDecimal.ONE);
    }

    @Test
    void createSession_shouldPersistFilmIdSnapshotFromBookingContext() {
        UUID bookingId = UUID.randomUUID();
        UUID showtimeId = UUID.randomUUID();
        UUID cinemaId = UUID.randomUUID();
        UUID filmId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        BookingGrpcClient.BookingPaymentContext bookingContext = new BookingGrpcClient.BookingPaymentContext(
                bookingId,
                showtimeId,
                cinemaId,
                filmId,
                userId,
                BigDecimal.valueOf(180000),
                LocalDateTime.now().plusMinutes(30),
                "PENDING",
                "UNPAID",
                BigDecimal.valueOf(150000),
                BigDecimal.valueOf(30000),
                null,
                null,
                null,
                BigDecimal.ZERO,
                BigDecimal.valueOf(180000),
                0L,
                0L);

        when(bookingGrpcClient.getBookingPaymentContext(bookingId)).thenReturn(bookingContext);
        when(paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .thenReturn(Optional.empty());
        stubSuccessfulCheckout();

        CreatePaymentSessionRequest request = new CreatePaymentSessionRequest();
        request.setBookingId(bookingId);
        request.setIdempotencyKey(UUID.randomUUID());
        String invoice = "PAY-" + bookingId + "-" + request.getIdempotencyKey();
        ActionMessageResponse response = paymentSessionService.createSession(request, userId, HeaderNames.ROLE_CUSTOMER);
        ArgumentCaptor<PaymentTransaction> transactionCaptor = ArgumentCaptor.forClass(PaymentTransaction.class);
        verify(paymentTransactionRepository).saveAndFlush(transactionCaptor.capture());
        when(paymentTransactionRepository.findByOrderInvoiceNumber(invoice))
                .thenReturn(Optional.of(transactionCaptor.getValue()));
        ActionMessageResponse repeated = paymentSessionService.createSession(request, userId, HeaderNames.ROLE_CUSTOMER);
        assertEquals(response.getMessage(), repeated.getMessage());
        verify(vnpayPaymentGateway).openCheckout(any(PaymentTransaction.class), any(), any());

        request.setLoyaltyPointsUsed(2000L);
        BusinessException conflict = assertThrows(BusinessException.class,
                () -> paymentSessionService.createSession(request, userId, HeaderNames.ROLE_CUSTOMER));
        assertEquals(ErrorCode.BAD_REQUEST, conflict.getErrorCode());

        verify(paymentTransactionRepository).saveAndFlush(any(PaymentTransaction.class));
        InOrder inOrder = inOrder(paymentTransactionRepository, vnpayPaymentGateway);
        inOrder.verify(vnpayPaymentGateway).openCheckout(any(PaymentTransaction.class), any(), any());
        inOrder.verify(paymentTransactionRepository).saveAndFlush(any(PaymentTransaction.class));

        PaymentTransaction saved = transactionCaptor.getValue();
        assertNotNull(response);
        assertEquals(SuccessMessage.PAYMENT_SESSION_CREATED.getMessage(), response.getMessage());
        assertEquals(filmId, saved.getFilmId());
        assertEquals("https://sandbox.vnpayment.vn/paymentv2/vpcpay.html", saved.getPayUrl());
        assertNull(saved.getResponsePayloadJson());
        verify(bookingGrpcClient).upsertBookingPromotionSnapshot(
                bookingId,
                null,
                null,
                null,
                BigDecimal.ZERO.setScale(0),
                BigDecimal.valueOf(180000).setScale(0),
                0L,
                180L);
    }

    @Test
    void createSession_shouldApplyPromotionSnapshotWhenCodeIsProvided() {
        UUID bookingId = UUID.randomUUID();
        UUID showtimeId = UUID.randomUUID();
        UUID cinemaId = UUID.randomUUID();
        UUID filmId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        BookingGrpcClient.BookingPaymentContext bookingContext = new BookingGrpcClient.BookingPaymentContext(
                bookingId,
                showtimeId,
                cinemaId,
                filmId,
                userId,
                BigDecimal.valueOf(180000),
                LocalDateTime.now().plusMinutes(30),
                "PENDING",
                "UNPAID",
                BigDecimal.valueOf(150000),
                BigDecimal.valueOf(30000),
                null,
                null,
                null,
                BigDecimal.ZERO,
                BigDecimal.valueOf(180000),
                0L,
                0L);

        when(bookingGrpcClient.getBookingPaymentContext(bookingId)).thenReturn(bookingContext);
        when(paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .thenReturn(Optional.empty());
        stubSuccessfulCheckout();
        UUID promotionId = UUID.randomUUID();
        when(promotionEngine.resolvePromotionForCheckout(
                isNull(),
                eq("CINEMASTAR10"),
                eq(BigDecimal.valueOf(180000)),
                eq(bookingContext),
                eq(userId)))
                .thenReturn(new PromotionQuote(
                        "CINEMASTAR10",
                        "CinemaStar 10%",
                        BigDecimal.valueOf(18000),
                        "Applied 10% discount",
                        promotionId));

        CreatePaymentSessionRequest request = new CreatePaymentSessionRequest();
        request.setBookingId(bookingId);
        request.setPromotionCode("CINEMASTAR10");

        ActionMessageResponse response = paymentSessionService.createSession(request, userId, HeaderNames.ROLE_CUSTOMER);

        ArgumentCaptor<PaymentTransaction> transactionCaptor = ArgumentCaptor.forClass(PaymentTransaction.class);
        verify(paymentTransactionRepository).saveAndFlush(transactionCaptor.capture());
        verify(paymentTransactionRepository).saveAndFlush(any(PaymentTransaction.class));
        InOrder inOrder = inOrder(paymentTransactionRepository, vnpayPaymentGateway);
        inOrder.verify(vnpayPaymentGateway).openCheckout(any(PaymentTransaction.class), any(), any());
        inOrder.verify(paymentTransactionRepository).saveAndFlush(any(PaymentTransaction.class));

        PaymentTransaction saved = transactionCaptor.getValue();
        assertNotNull(response);
        assertEquals(SuccessMessage.PAYMENT_SESSION_CREATED.getMessage(), response.getMessage());
        assertEquals("CINEMASTAR10", saved.getPromotionCode());
        assertEquals(BigDecimal.valueOf(18000), saved.getPromotionDiscountAmount());
        assertEquals(BigDecimal.valueOf(162000), saved.getAmount());
        assertNull(saved.getResponsePayloadJson());
        verify(bookingGrpcClient).upsertBookingPromotionSnapshot(
                bookingId,
                promotionId,
                "CINEMASTAR10",
                "CinemaStar 10%",
                BigDecimal.valueOf(18000).setScale(0),
                BigDecimal.valueOf(162000).setScale(0),
                0L,
                162L);
    }

    @Test
    void createSession_shouldApplyPromotionSnapshotWhenPromotionIdIsProvided() {
        UUID bookingId = UUID.randomUUID();
        UUID showtimeId = UUID.randomUUID();
        UUID cinemaId = UUID.randomUUID();
        UUID filmId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID promotionId = UUID.randomUUID();

        BookingGrpcClient.BookingPaymentContext bookingContext = new BookingGrpcClient.BookingPaymentContext(
                bookingId,
                showtimeId,
                cinemaId,
                filmId,
                userId,
                BigDecimal.valueOf(180000),
                LocalDateTime.now().plusMinutes(30),
                "PENDING",
                "UNPAID",
                BigDecimal.valueOf(150000),
                BigDecimal.valueOf(30000),
                null,
                null,
                null,
                BigDecimal.ZERO,
                BigDecimal.valueOf(180000),
                0L,
                0L);

        when(bookingGrpcClient.getBookingPaymentContext(bookingId)).thenReturn(bookingContext);
        when(paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .thenReturn(Optional.empty());
        stubSuccessfulCheckout();
        when(promotionEngine.resolvePromotionForCheckout(
                eq(promotionId),
                eq(""),
                eq(BigDecimal.valueOf(180000)),
                eq(bookingContext),
                eq(userId)))
                .thenReturn(new PromotionQuote(
                        "CINEMASTAR10",
                        "CinemaStar 10%",
                        BigDecimal.valueOf(18000),
                        "Applied 10% discount",
                        promotionId));

        CreatePaymentSessionRequest request = new CreatePaymentSessionRequest();
        request.setBookingId(bookingId);
        request.setPromotionId(promotionId);

        ActionMessageResponse response = paymentSessionService.createSession(request, userId, HeaderNames.ROLE_CUSTOMER);

        ArgumentCaptor<PaymentTransaction> transactionCaptor = ArgumentCaptor.forClass(PaymentTransaction.class);
        verify(paymentTransactionRepository).saveAndFlush(transactionCaptor.capture());
        verify(paymentTransactionRepository).saveAndFlush(any(PaymentTransaction.class));
        PaymentTransaction saved = transactionCaptor.getValue();
        assertNotNull(response);
        assertEquals("CINEMASTAR10", saved.getPromotionCode());
        assertEquals(BigDecimal.valueOf(18000), saved.getPromotionDiscountAmount());
        verify(bookingGrpcClient).upsertBookingPromotionSnapshot(
                bookingId,
                promotionId,
                "CINEMASTAR10",
                "CinemaStar 10%",
                BigDecimal.valueOf(18000).setScale(0),
                BigDecimal.valueOf(162000).setScale(0),
                0L,
                162L);
    }

    @Test
    void createSession_shouldApplyLoyaltyPointsAndStoreSnapshot() {
        UUID bookingId = UUID.randomUUID();
        UUID showtimeId = UUID.randomUUID();
        UUID cinemaId = UUID.randomUUID();
        UUID filmId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        BookingGrpcClient.BookingPaymentContext bookingContext = new BookingGrpcClient.BookingPaymentContext(
                bookingId,
                showtimeId,
                cinemaId,
                filmId,
                userId,
                BigDecimal.valueOf(180000),
                LocalDateTime.now().plusMinutes(30),
                "PENDING",
                "UNPAID",
                BigDecimal.valueOf(150000),
                BigDecimal.valueOf(30000),
                null,
                null,
                null,
                BigDecimal.ZERO,
                BigDecimal.valueOf(180000),
                0L,
                0L);

        when(bookingGrpcClient.getBookingPaymentContext(bookingId)).thenReturn(bookingContext);
        when(paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .thenReturn(Optional.empty());
        when(userGrpcClient.getUserBasicById(userId))
                .thenReturn(new UserGrpcClient.UserBasicInfo(
                        userId,
                        "Customer",
                        50000L,
                        BigDecimal.ZERO,
                        "GOLD",
                        "Gold",
                        3,
                        BigDecimal.valueOf(1000),
                        BigDecimal.valueOf(2)));
        stubSuccessfulCheckout();

        CreatePaymentSessionRequest request = new CreatePaymentSessionRequest();
        request.setBookingId(bookingId);
        request.setLoyaltyPointsUsed(20000L);

        ActionMessageResponse response = paymentSessionService.createSession(request, userId, HeaderNames.ROLE_CUSTOMER);

        ArgumentCaptor<PaymentTransaction> transactionCaptor = ArgumentCaptor.forClass(PaymentTransaction.class);
        verify(paymentTransactionRepository).saveAndFlush(transactionCaptor.capture());
        PaymentTransaction saved = transactionCaptor.getValue();

        assertNotNull(response);
        assertEquals(SuccessMessage.PAYMENT_SESSION_CREATED.getMessage(), response.getMessage());
        assertEquals(Long.valueOf(20000L), saved.getLoyaltyPointsUsed());
        assertEquals(Long.valueOf(320L), saved.getLoyaltyPointsEarned());
        assertEquals(BigDecimal.valueOf(160000), saved.getAmount());
        assertEquals("GOLD", saved.getCustomerRankCode());
        assertEquals(BigDecimal.valueOf(1000), saved.getEarningAmountUnit());
        assertEquals(BigDecimal.valueOf(2), saved.getEarningPointsPerUnit());
        verify(userGrpcClient).getUserBasicById(userId);
        verify(bookingGrpcClient).upsertBookingPromotionSnapshot(
                bookingId,
                null,
                null,
                null,
                BigDecimal.ZERO.setScale(0),
                BigDecimal.valueOf(160000).setScale(0),
                20000L,
                320L);
    }

    @Test
    void createSession_shouldRoundUpEarnedLoyaltyPointsWhenAmountHasRemainder() {
        UUID bookingId = UUID.randomUUID();
        UUID showtimeId = UUID.randomUUID();
        UUID cinemaId = UUID.randomUUID();
        UUID filmId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        BookingGrpcClient.BookingPaymentContext bookingContext = new BookingGrpcClient.BookingPaymentContext(
                bookingId,
                showtimeId,
                cinemaId,
                filmId,
                userId,
                BigDecimal.valueOf(180001),
                LocalDateTime.now().plusMinutes(30),
                "PENDING",
                "UNPAID",
                BigDecimal.valueOf(150000),
                BigDecimal.valueOf(30001),
                null,
                null,
                null,
                BigDecimal.ZERO,
                BigDecimal.valueOf(180001),
                0L,
                0L);

        when(bookingGrpcClient.getBookingPaymentContext(bookingId)).thenReturn(bookingContext);
        when(paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .thenReturn(Optional.empty());
        stubSuccessfulCheckout();

        CreatePaymentSessionRequest request = new CreatePaymentSessionRequest();
        request.setBookingId(bookingId);

        ActionMessageResponse response = paymentSessionService.createSession(request, userId, HeaderNames.ROLE_CUSTOMER);

        ArgumentCaptor<PaymentTransaction> transactionCaptor = ArgumentCaptor.forClass(PaymentTransaction.class);
        verify(paymentTransactionRepository).saveAndFlush(transactionCaptor.capture());
        PaymentTransaction saved = transactionCaptor.getValue();

        assertNotNull(response);
        assertEquals(Long.valueOf(181L), saved.getLoyaltyPointsEarned());
        assertEquals(BigDecimal.valueOf(180001), saved.getAmount());
    }

    @Test
    void createSession_shouldRejectLoyaltyPointsWhenBalanceIsInsufficient() {
        UUID bookingId = UUID.randomUUID();
        UUID showtimeId = UUID.randomUUID();
        UUID cinemaId = UUID.randomUUID();
        UUID filmId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        BookingGrpcClient.BookingPaymentContext bookingContext = new BookingGrpcClient.BookingPaymentContext(
                bookingId,
                showtimeId,
                cinemaId,
                filmId,
                userId,
                BigDecimal.valueOf(180000),
                LocalDateTime.now().plusMinutes(30),
                "PENDING",
                "UNPAID",
                BigDecimal.valueOf(150000),
                BigDecimal.valueOf(30000),
                null,
                null,
                null,
                BigDecimal.ZERO,
                BigDecimal.valueOf(180000),
                0L,
                0L);

        when(bookingGrpcClient.getBookingPaymentContext(bookingId)).thenReturn(bookingContext);
        when(paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .thenReturn(Optional.empty());
        when(userGrpcClient.getUserBasicById(userId))
                .thenReturn(new UserGrpcClient.UserBasicInfo(
                        userId,
                        "Customer",
                        10000L,
                        BigDecimal.ZERO,
                        "BRONZE",
                        "Bronze",
                        1,
                        BigDecimal.valueOf(1000),
                        BigDecimal.ONE));

        CreatePaymentSessionRequest request = new CreatePaymentSessionRequest();
        request.setBookingId(bookingId);
        request.setLoyaltyPointsUsed(20000L);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> paymentSessionService.createSession(request, userId, HeaderNames.ROLE_CUSTOMER));

        assertEquals(ErrorCode.LOYALTY_POINTS_INSUFFICIENT, exception.getErrorCode());
        verify(paymentTransactionRepository, times(0)).saveAndFlush(any(PaymentTransaction.class));
        verify(vnpayPaymentGateway, never()).openCheckout(any(), any(), any());
    }

    @Test
    void createSession_shouldReuseLatestTransactionByPromotionIdSnapshotEvenWhenCodeChanges() {
        UUID bookingId = UUID.randomUUID();
        UUID cinemaId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        UUID requesterId = ownerId;
        UUID promotionId = UUID.randomUUID();

        BookingGrpcClient.BookingPaymentContext bookingContext = buildBookingContext(
                bookingId,
                cinemaId,
                ownerId,
                "PENDING",
                "UNPAID");
        PaymentTransaction latest = buildReusableTransaction(bookingId, ownerId);

        when(bookingGrpcClient.getBookingPaymentContext(bookingId)).thenReturn(bookingContext);
        when(paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .thenReturn(Optional.of(latest));
        when(paymentTransactionPromotionRepository.findAllByPaymentTransactionIdOrderByApplyOrderAsc(latest.getId()))
                .thenReturn(List.of(buildTransactionPromotion(latest.getId(), promotionId, "OLD-CODE")));

        CreatePaymentSessionRequest request = new CreatePaymentSessionRequest();
        request.setBookingId(bookingId);
        request.setPromotionId(promotionId);

        ActionMessageResponse response = paymentSessionService.createSession(request, requesterId, HeaderNames.ROLE_CUSTOMER);

        assertNotNull(response);
        assertEquals(SuccessMessage.PAYMENT_SESSION_CREATED.getMessage(), response.getMessage());
        verify(paymentTransactionRepository, times(0)).saveAndFlush(any(PaymentTransaction.class));
        verify(vnpayPaymentGateway, never()).openCheckout(any(), any(), any());
        verifyNoInteractions(promotionEngine);
    }

    @Test
    void createSession_shouldRejectCustomerForAnotherUserBooking() {
        UUID bookingId = UUID.randomUUID();
        UUID cinemaId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        UUID requesterId = UUID.randomUUID();

        BookingGrpcClient.BookingPaymentContext bookingContext = buildBookingContext(
                bookingId,
                cinemaId,
                ownerId,
                "PENDING",
                "UNPAID");
        when(bookingGrpcClient.getBookingPaymentContext(bookingId)).thenReturn(bookingContext);

        CreatePaymentSessionRequest request = new CreatePaymentSessionRequest();
        request.setBookingId(bookingId);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> paymentSessionService.createSession(request, requesterId, HeaderNames.ROLE_CUSTOMER));
        assertEquals(ErrorCode.FORBIDDEN, exception.getErrorCode());
    }

    @Test
    void createSession_shouldAllowStaffWithinAssignedCinema() {
        UUID bookingId = UUID.randomUUID();
        UUID cinemaId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        UUID requesterId = UUID.randomUUID();

        BookingGrpcClient.BookingPaymentContext bookingContext = buildBookingContext(
                bookingId,
                cinemaId,
                ownerId,
                "PENDING",
                "UNPAID");
        when(bookingGrpcClient.getBookingPaymentContext(bookingId)).thenReturn(bookingContext);
        when(paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .thenReturn(Optional.of(buildReusableTransaction(bookingId, UUID.randomUUID())));
        when(cinemaGrpcClient.getCinemasByUserId(requesterId, HeaderNames.ROLE_STAFF))
                .thenReturn(List.of(new CinemaGrpcClient.CinemaSummary(cinemaId, "Cinema 1")));

        CreatePaymentSessionRequest request = new CreatePaymentSessionRequest();
        request.setBookingId(bookingId);

        ActionMessageResponse response = paymentSessionService.createSession(request, requesterId, HeaderNames.ROLE_STAFF);

        assertEquals(SuccessMessage.PAYMENT_SESSION_CREATED.getMessage(), response.getMessage());
        verify(paymentTransactionRepository).findFirstByBookingIdOrderByTimeCreatedDesc(bookingId);
        verify(paymentTransactionRepository, times(0)).saveAndFlush(any(PaymentTransaction.class));
        verify(vnpayPaymentGateway, never()).openCheckout(any(), any(), any());
    }

    @Test
    void createSession_shouldRejectStaffOutsideAssignedCinema() {
        UUID bookingId = UUID.randomUUID();
        UUID bookingCinemaId = UUID.randomUUID();
        UUID assignedCinemaId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        UUID requesterId = UUID.randomUUID();

        BookingGrpcClient.BookingPaymentContext bookingContext = buildBookingContext(
                bookingId,
                bookingCinemaId,
                ownerId,
                "PENDING",
                "UNPAID");
        when(bookingGrpcClient.getBookingPaymentContext(bookingId)).thenReturn(bookingContext);
        when(cinemaGrpcClient.getCinemasByUserId(requesterId, HeaderNames.ROLE_STAFF))
                .thenReturn(List.of(new CinemaGrpcClient.CinemaSummary(assignedCinemaId, "Cinema 2")));

        CreatePaymentSessionRequest request = new CreatePaymentSessionRequest();
        request.setBookingId(bookingId);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> paymentSessionService.createSession(request, requesterId, HeaderNames.ROLE_STAFF));
        assertEquals(ErrorCode.FORBIDDEN, exception.getErrorCode());
    }

    @Test
    void createSession_shouldAllowManagerWithinManagedCinema() {
        UUID bookingId = UUID.randomUUID();
        UUID cinemaId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        UUID requesterId = UUID.randomUUID();

        BookingGrpcClient.BookingPaymentContext bookingContext = buildBookingContext(
                bookingId,
                cinemaId,
                ownerId,
                "PENDING",
                "UNPAID");
        when(bookingGrpcClient.getBookingPaymentContext(bookingId)).thenReturn(bookingContext);
        when(paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .thenReturn(Optional.of(buildReusableTransaction(bookingId, UUID.randomUUID())));
        when(cinemaGrpcClient.getCinemasByUserId(requesterId, HeaderNames.ROLE_MANAGER))
                .thenReturn(List.of(new CinemaGrpcClient.CinemaSummary(cinemaId, "Cinema 1")));

        CreatePaymentSessionRequest request = new CreatePaymentSessionRequest();
        request.setBookingId(bookingId);

        ActionMessageResponse response = paymentSessionService.createSession(request, requesterId, HeaderNames.ROLE_MANAGER);

        assertEquals(SuccessMessage.PAYMENT_SESSION_CREATED.getMessage(), response.getMessage());
        verify(paymentTransactionRepository).findFirstByBookingIdOrderByTimeCreatedDesc(bookingId);
        verify(paymentTransactionRepository, times(0)).saveAndFlush(any(PaymentTransaction.class));
        verify(vnpayPaymentGateway, never()).openCheckout(any(), any(), any());
    }

    @Test
    void createSession_shouldAllowAdminAcrossCinemaScope() {
        UUID bookingId = UUID.randomUUID();
        UUID cinemaId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        UUID requesterId = UUID.randomUUID();

        BookingGrpcClient.BookingPaymentContext bookingContext = buildBookingContext(
                bookingId,
                cinemaId,
                ownerId,
                "PENDING",
                "UNPAID");
        when(bookingGrpcClient.getBookingPaymentContext(bookingId)).thenReturn(bookingContext);
        when(paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .thenReturn(Optional.of(buildReusableTransaction(bookingId, UUID.randomUUID())));

        CreatePaymentSessionRequest request = new CreatePaymentSessionRequest();
        request.setBookingId(bookingId);

        ActionMessageResponse response = paymentSessionService.createSession(request, requesterId, HeaderNames.ROLE_ADMIN);

        assertEquals(SuccessMessage.PAYMENT_SESSION_CREATED.getMessage(), response.getMessage());
        verify(paymentTransactionRepository).findFirstByBookingIdOrderByTimeCreatedDesc(bookingId);
        verify(paymentTransactionRepository, times(0)).saveAndFlush(any(PaymentTransaction.class));
        verifyNoInteractions(cinemaGrpcClient);
        verify(vnpayPaymentGateway, never()).openCheckout(any(), any(), any());
    }

    @Test
    void getSession_shouldAllowStaffWithinAssignedCinemaAndReturnQrCodeUrl() {
        UUID bookingId = UUID.randomUUID();
        UUID cinemaId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        UUID requesterId = UUID.randomUUID();

        PaymentTransaction transaction = buildReusableTransaction(bookingId, ownerId);
        transaction.setCinemaId(cinemaId);
        transaction.setStatus(PaymentTransactionStatus.PENDING);
        transaction.setResponsePayloadJson("{\"qrCodeUrl\":\"https://momo.example.com/qr\"}");

        when(paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .thenReturn(Optional.of(transaction));
        when(cinemaGrpcClient.getCinemasByUserId(requesterId, HeaderNames.ROLE_STAFF))
                .thenReturn(List.of(new CinemaGrpcClient.CinemaSummary(cinemaId, "Cinema 1")));

        PaymentSessionResponse response = paymentSessionService.getSession(bookingId, requesterId, HeaderNames.ROLE_STAFF);

        assertNotNull(response);
        assertEquals(bookingId, response.getBookingId());
        assertEquals("https://momo.example.com/qr", response.getQrCodeUrl());
        assertNull(response.getCompletedByUserId());
        assertNull(response.getCompletedByRole());
        verifyNoInteractions(bookingGrpcClient);
    }

    @Test
    void completeSession_shouldMarkPaidAndStoreAuditForStaff() {
        UUID bookingId = UUID.randomUUID();
        UUID cinemaId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        UUID requesterId = UUID.randomUUID();

        PaymentTransaction transaction = buildPendingTransaction("PAY-" + UUID.randomUUID(), BigDecimal.valueOf(180000));
        transaction.setBookingId(bookingId);
        transaction.setCinemaId(cinemaId);
        transaction.setUserId(ownerId);
        transaction.setStatus(PaymentTransactionStatus.PENDING);
        transaction.setProviderRef("OLD_PROVIDER");
        transaction.setLoyaltyPointsEarned(180L);

        when(paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .thenReturn(Optional.of(transaction));
        when(paymentTransactionRepository.save(any(PaymentTransaction.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(cinemaGrpcClient.getCinemasByUserId(requesterId, HeaderNames.ROLE_STAFF))
                .thenReturn(List.of(new CinemaGrpcClient.CinemaSummary(cinemaId, "Cinema 1")));

        ActionMessageResponse response = paymentSessionService.completeSession(bookingId, requesterId, HeaderNames.ROLE_STAFF);

        assertEquals(SuccessMessage.PAYMENT_SESSION_COMPLETED.getMessage(), response.getMessage());
        assertEquals(PaymentTransactionStatus.PAID, transaction.getStatus());
        assertNotNull(transaction.getPaidAt());
        assertNull(transaction.getProviderRef());
        assertNull(transaction.getFailureReason());
        assertEquals(requesterId, transaction.getCompletedByUserId());
        assertEquals(HeaderNames.ROLE_STAFF, transaction.getCompletedByRole());
        verify(bookingGrpcClient).confirmBookingPayment(
                bookingId,
                transaction.getAmount(),
                transaction.getPaymentMethod(),
                null,
                transaction.getOrderInvoiceNumber(),
                0L,
                180L, transaction.getId());
    }

    @Test
    void completeSession_shouldSettleLoyaltyPointsWhenFallbackApiIsUsed() {
        UUID bookingId = UUID.randomUUID();
        UUID cinemaId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        UUID requesterId = UUID.randomUUID();

        PaymentTransaction transaction = buildPendingTransaction("PAY-" + UUID.randomUUID(), BigDecimal.valueOf(180000));
        transaction.setBookingId(bookingId);
        transaction.setCinemaId(cinemaId);
        transaction.setUserId(ownerId);
        transaction.setStatus(PaymentTransactionStatus.PENDING);
        transaction.setProviderRef("OLD_PROVIDER");
        transaction.setLoyaltyPointsUsed(20000L);
        transaction.setLoyaltyPointsEarned(160L);

        when(paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .thenReturn(Optional.of(transaction));
        when(paymentTransactionRepository.save(any(PaymentTransaction.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(cinemaGrpcClient.getCinemasByUserId(requesterId, HeaderNames.ROLE_STAFF))
                .thenReturn(List.of(new CinemaGrpcClient.CinemaSummary(cinemaId, "Cinema 1")));

        ActionMessageResponse response = paymentSessionService.completeSession(bookingId, requesterId, HeaderNames.ROLE_STAFF);

        assertEquals(SuccessMessage.PAYMENT_SESSION_COMPLETED.getMessage(), response.getMessage());
        assertEquals(PaymentTransactionStatus.PAID, transaction.getStatus());
        assertNotNull(transaction.getPaidAt());
        verify(bookingGrpcClient).confirmBookingPayment(
                bookingId,
                transaction.getAmount(),
                transaction.getPaymentMethod(),
                null,
                transaction.getOrderInvoiceNumber(),
                20000L,
                160L, transaction.getId());
        verify(paymentLoyaltyOutboxService).enqueueIfNeeded(transaction, "completeSession");
    }

    @Test
    void completeSession_shouldPreserveBookingBusinessErrorCode() {
        UUID bookingId = UUID.randomUUID();
        UUID cinemaId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        UUID requesterId = UUID.randomUUID();

        PaymentTransaction transaction = buildPendingTransaction("PAY-" + UUID.randomUUID(), BigDecimal.valueOf(180000));
        transaction.setBookingId(bookingId);
        transaction.setCinemaId(cinemaId);
        transaction.setUserId(ownerId);
        transaction.setStatus(PaymentTransactionStatus.PENDING);
        transaction.setLoyaltyPointsEarned(180L);

        when(paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .thenReturn(Optional.of(transaction));
        when(paymentTransactionRepository.save(any(PaymentTransaction.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(cinemaGrpcClient.getCinemasByUserId(requesterId, HeaderNames.ROLE_STAFF))
                .thenReturn(List.of(new CinemaGrpcClient.CinemaSummary(cinemaId, "Cinema 1")));
        when(bookingGrpcClient.confirmBookingPayment(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(), any())).thenThrow(new BusinessException(ErrorCode.BOOKING_EXPIRED));

        BusinessException exception = assertThrows(BusinessException.class,
                () -> paymentSessionService.completeSession(bookingId, requesterId, HeaderNames.ROLE_STAFF));

        assertEquals(ErrorCode.BOOKING_EXPIRED, exception.getErrorCode());
        assertEquals(PaymentTransactionStatus.PAID, transaction.getStatus());
        assertEquals("BOOKING_CONFIRM_FAILED:BOOKING_EXPIRED", transaction.getFailureReason());
        verify(bookingGrpcClient, times(1)).confirmBookingPayment(
                bookingId,
                transaction.getAmount(),
                transaction.getPaymentMethod(),
                null,
                transaction.getOrderInvoiceNumber(),
                0L,
                180L, transaction.getId());
    }

    @Test
    void listSelectablePromotions_shouldReuseBookingContextOnce() {
        UUID bookingId = UUID.randomUUID();
        UUID cinemaId = UUID.randomUUID();
        UUID requesterId = UUID.randomUUID();

        BookingGrpcClient.BookingPaymentContext bookingContext = buildBookingContext(
                bookingId,
                cinemaId,
                requesterId,
                "PENDING",
                "UNPAID");

        PromotionSelectionResponse expected = PromotionSelectionResponse.builder()
                .bookingId(bookingId)
                .originalAmount(BigDecimal.valueOf(180000))
                .promotions(List.of())
                .build();

        when(bookingGrpcClient.getBookingPaymentContext(bookingId)).thenReturn(bookingContext);
        when(promotionEngine.listSelectablePromotions(bookingContext, requesterId)).thenReturn(expected);

        PromotionSelectionResponse response = paymentSessionService.listSelectablePromotions(bookingId, requesterId);

        assertEquals(expected, response);
        verify(bookingGrpcClient, times(1)).getBookingPaymentContext(bookingId);
        verify(promotionEngine, times(1)).listSelectablePromotions(bookingContext, requesterId);
    }

    @Test
    void completeSession_shouldAllowAdminAcrossCinemaScope() {
        UUID bookingId = UUID.randomUUID();
        UUID requesterId = UUID.randomUUID();

        PaymentTransaction transaction = buildPendingTransaction("PAY-" + UUID.randomUUID(), BigDecimal.valueOf(180000));
        transaction.setBookingId(bookingId);
        transaction.setCinemaId(UUID.randomUUID());

        when(paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .thenReturn(Optional.of(transaction));
        when(paymentTransactionRepository.save(any(PaymentTransaction.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        ActionMessageResponse response = paymentSessionService.completeSession(bookingId, requesterId, HeaderNames.ROLE_ADMIN);

        assertEquals(SuccessMessage.PAYMENT_SESSION_COMPLETED.getMessage(), response.getMessage());
        assertEquals(requesterId, transaction.getCompletedByUserId());
        assertEquals(HeaderNames.ROLE_ADMIN, transaction.getCompletedByRole());
        verifyNoInteractions(cinemaGrpcClient);
        verify(bookingGrpcClient).confirmBookingPayment(
                bookingId,
                transaction.getAmount(),
                transaction.getPaymentMethod(),
                null,
                transaction.getOrderInvoiceNumber(),
                0L,
                180L, transaction.getId());
    }

    @Test
    void completeSession_shouldRejectCustomerRole() {
        UUID bookingId = UUID.randomUUID();
        UUID requesterId = UUID.randomUUID();

        PaymentTransaction transaction = buildPendingTransaction("PAY-" + UUID.randomUUID(), BigDecimal.valueOf(180000));
        transaction.setBookingId(bookingId);
        transaction.setCinemaId(UUID.randomUUID());

        when(paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .thenReturn(Optional.of(transaction));

        BusinessException exception = assertThrows(BusinessException.class,
                () -> paymentSessionService.completeSession(bookingId, requesterId, HeaderNames.ROLE_CUSTOMER));
        assertEquals(ErrorCode.FORBIDDEN, exception.getErrorCode());
        verifyNoInteractions(bookingGrpcClient, cinemaGrpcClient);
    }

    @Test
    void completeSession_shouldBeIdempotentWhenAlreadyPaid() {
        UUID bookingId = UUID.randomUUID();
        UUID requesterId = UUID.randomUUID();

        PaymentTransaction transaction = buildPendingTransaction("PAY-" + UUID.randomUUID(), BigDecimal.valueOf(180000));
        transaction.setBookingId(bookingId);
        transaction.setCinemaId(UUID.randomUUID());
        transaction.setStatus(PaymentTransactionStatus.PAID);
        transaction.setCompletedByUserId(UUID.randomUUID());
        transaction.setCompletedByRole(HeaderNames.ROLE_ADMIN);

        when(paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .thenReturn(Optional.of(transaction));

        ActionMessageResponse response = paymentSessionService.completeSession(bookingId, requesterId, HeaderNames.ROLE_ADMIN);

        assertEquals(SuccessMessage.PAYMENT_SESSION_COMPLETED.getMessage(), response.getMessage());
        verify(paymentTransactionRepository, times(0)).save(any(PaymentTransaction.class));
        verifyNoInteractions(bookingGrpcClient, cinemaGrpcClient);
    }

    @Test
    void getAllCinemaRevenueReport_shouldFilterByCinemaAndFilmBeforeAggregating() {
        UUID cinema1 = UUID.randomUUID();
        UUID cinema2 = UUID.randomUUID();
        UUID film1 = UUID.randomUUID();
        UUID film2 = UUID.randomUUID();

        when(cinemaGrpcClient.getAllActiveCinemas()).thenReturn(List.of(
                new CinemaGrpcClient.CinemaSummary(cinema1, "Cinema 1"),
                new CinemaGrpcClient.CinemaSummary(cinema2, "Cinema 2")));

        PaymentTransaction tx1 = buildTransaction(cinema1, film1, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 9, 0), null,
                BigDecimal.valueOf(100000), BigDecimal.ZERO, BigDecimal.valueOf(10000),
                "CINEMASTAR10", "CinemaStar 10%");
        tx1.setLoyaltyPointsUsed(5L);
        PaymentTransaction tx2 = buildTransaction(cinema1, film2, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 10, 0), null,
                BigDecimal.valueOf(120000), BigDecimal.ZERO, BigDecimal.ZERO,
                null, null);
        PaymentTransaction tx3 = buildTransaction(cinema2, film1, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 11, 0), null,
                BigDecimal.valueOf(130000), BigDecimal.ZERO, BigDecimal.valueOf(5000),
                "WEEKDAY15", "Weekday 15%");

        when(paymentTransactionRepositoryImpl.findAllForRevenueReport(
                anyCollection(),
                anyCollection(),
                any(),
                any()))
                .thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked")
                    List<UUID> cinemaIds = (List<UUID>) invocation.getArgument(0);
                    @SuppressWarnings("unchecked")
                    List<UUID> filmIds = (List<UUID>) invocation.getArgument(1);
                    LocalDateTime from = invocation.getArgument(2);
                    LocalDateTime to = invocation.getArgument(3);
                    return List.of(tx1, tx2, tx3).stream()
                            .filter(tx -> cinemaIds.contains(tx.getCinemaId()))
                            .filter(tx -> filmIds == null || filmIds.isEmpty() || filmIds.contains(tx.getFilmId()))
                            .filter(tx -> tx.getPaidAt() != null
                                    && (from == null || !tx.getPaidAt().isBefore(from))
                                    && (to == null || !tx.getPaidAt().isAfter(to)))
                            .toList();
                });

        PageRequest<CinemaRevenueField> pageRequest = new PageRequest<>();
        pageRequest.setPage(1);
        pageRequest.setSize(10);

        CinemaRevenueReportRequest request = CinemaRevenueReportRequest.builder()
                .cinemaIds(List.of(cinema1))
                .filmIds(List.of(film1))
                .pageRequest(pageRequest)
                .build();

        CinemaRevenueReportResponse response = paymentSessionService.getAllCinemaRevenueReport(request);

        ArgumentCaptor<List<UUID>> cinemaIdsCaptor = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<UUID>> filmIdsCaptor = ArgumentCaptor.forClass(List.class);
        verify(paymentTransactionRepositoryImpl).findAllForRevenueReport(
                cinemaIdsCaptor.capture(),
                filmIdsCaptor.capture(),
                any(),
                any());

        assertEquals(List.of(cinema1), cinemaIdsCaptor.getValue());
        assertEquals(List.of(film1), filmIdsCaptor.getValue());
        assertEquals(1L, response.total().totalTransactions());
        assertEquals(1, response.items().size());
        assertEquals(cinema1, response.items().get(0).cinemaId());
        assertEquals(1L, response.items().get(0).totalTransactions());
        assertEquals("CINEMASTAR10", response.items().get(0).promotionCode());
        assertEquals("CinemaStar 10%", response.items().get(0).promotionName());
        assertEquals(BigDecimal.valueOf(10000), response.items().get(0).promotionDiscountAmount());
        assertEquals(BigDecimal.valueOf(5), response.items().get(0).loyaltyPointsDiscountAmount());
        assertEquals("CINEMASTAR10", response.total().promotionCode());
        assertEquals("CinemaStar 10%", response.total().promotionName());
        assertEquals(BigDecimal.valueOf(10000), response.total().promotionDiscountAmount());
        assertEquals(BigDecimal.valueOf(5), response.total().loyaltyPointsDiscountAmount());
    }

    @Test
    void getAllCinemaRevenueReport_shouldKeepPromotionDiscountZeroWhenNotApplied() {
        UUID cinema1 = UUID.randomUUID();
        UUID film1 = UUID.randomUUID();

        when(cinemaGrpcClient.getAllActiveCinemas()).thenReturn(List.of(
                new CinemaGrpcClient.CinemaSummary(cinema1, "Cinema 1")));

        PaymentTransaction tx1 = buildTransaction(cinema1, film1, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 9, 0), null,
                BigDecimal.valueOf(100000), BigDecimal.ZERO, BigDecimal.ZERO,
                null, null);

        when(paymentTransactionRepositoryImpl.findAllForRevenueReport(
                anyCollection(),
                isNull(),
                any(),
                any()))
                .thenReturn(List.of(tx1));

        PageRequest<CinemaRevenueField> pageRequest = new PageRequest<>();
        pageRequest.setPage(1);
        pageRequest.setSize(10);

        CinemaRevenueReportRequest request = CinemaRevenueReportRequest.builder()
                .pageRequest(pageRequest)
                .build();

        CinemaRevenueReportResponse response = paymentSessionService.getAllCinemaRevenueReport(request);

        assertEquals(BigDecimal.ZERO.setScale(0), response.items().get(0).promotionDiscountAmount());
        assertEquals(BigDecimal.ZERO.setScale(0), response.items().get(0).loyaltyPointsDiscountAmount());
        assertEquals("", response.items().get(0).promotionCode());
        assertEquals("", response.items().get(0).promotionName());
        assertEquals(BigDecimal.ZERO.setScale(0), response.total().promotionDiscountAmount());
        assertEquals(BigDecimal.ZERO.setScale(0), response.total().loyaltyPointsDiscountAmount());
        assertEquals("", response.total().promotionCode());
        assertEquals("", response.total().promotionName());
    }

    @Test
    void exportCinemaRevenueReport_shouldIncludeLoyaltyPointsDiscountColumn() throws Exception {
        UUID cinema1 = UUID.randomUUID();
        UUID film1 = UUID.randomUUID();

        when(httpRequest.getHeader(com.cinema.http.HeaderNames.X_USER_ROLE))
                .thenReturn(HeaderNames.ROLE_ADMIN);
        when(cinemaGrpcClient.getAllActiveCinemas()).thenReturn(List.of(
                new CinemaGrpcClient.CinemaSummary(cinema1, "Cinema 1")));

        PaymentTransaction tx1 = buildTransaction(cinema1, film1, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 9, 0), null,
                BigDecimal.valueOf(100000), BigDecimal.ZERO, BigDecimal.valueOf(10000),
                "CINEMASTAR10", "CinemaStar 10%");
        tx1.setLoyaltyPointsUsed(5L);

        when(paymentTransactionRepositoryImpl.findAllForRevenueReport(
                anyCollection(),
                isNull(),
                any(),
                any()))
                .thenReturn(List.of(tx1));

        PageRequest<CinemaRevenueField> pageRequest = new PageRequest<>();
        pageRequest.setPage(1);
        pageRequest.setSize(10);

        CinemaRevenueReportRequest request = CinemaRevenueReportRequest.builder()
                .pageRequest(pageRequest)
                .build();

        byte[] file = paymentSessionService.exportCinemaRevenueReport(request, httpRequest);

        try (org.apache.poi.xssf.usermodel.XSSFWorkbook workbook =
                     new org.apache.poi.xssf.usermodel.XSSFWorkbook(new ByteArrayInputStream(file))) {
            org.apache.poi.ss.usermodel.Sheet sheet = workbook.getSheetAt(0);
            assertEquals("Tiền giảm từ điểm", sheet.getRow(1).getCell(14).getStringCellValue());
            assertEquals(5d, sheet.getRow(2).getCell(14).getNumericCellValue());
        }
    }

    @Test
    void getAllCinemaRevenueReport_shouldAllowOnlyFromDate() {
        UUID cinema1 = UUID.randomUUID();
        LocalDateTime from = LocalDateTime.of(2026, 5, 29, 9, 30);

        when(cinemaGrpcClient.getAllActiveCinemas()).thenReturn(List.of(
                new CinemaGrpcClient.CinemaSummary(cinema1, "Cinema 1")));
        when(paymentTransactionRepositoryImpl.findAllForRevenueReport(
                anyCollection(),
                isNull(),
                any(),
                any()))
                .thenReturn(List.of());

        PageRequest<CinemaRevenueField> pageRequest = new PageRequest<>();
        pageRequest.setPage(1);
        pageRequest.setSize(10);

        CinemaRevenueReportRequest request = CinemaRevenueReportRequest.builder()
                .dateRange(DateRange.builder().from(from).build())
                .pageRequest(pageRequest)
                .build();

        CinemaRevenueReportResponse response = paymentSessionService.getAllCinemaRevenueReport(request);

        assertEquals(from, response.from());
        assertEquals(null, response.to());
        verify(paymentTransactionRepositoryImpl).findAllForRevenueReport(
                anyCollection(),
                isNull(),
                eq(from),
                isNull());
    }

    @Test
    void getAllCinemaRevenueReport_shouldAllowOnlyToDate() {
        UUID cinema1 = UUID.randomUUID();
        LocalDateTime to = LocalDateTime.of(2026, 5, 29, 18, 0);

        when(cinemaGrpcClient.getAllActiveCinemas()).thenReturn(List.of(
                new CinemaGrpcClient.CinemaSummary(cinema1, "Cinema 1")));
        when(paymentTransactionRepositoryImpl.findAllForRevenueReport(
                anyCollection(),
                isNull(),
                any(),
                any()))
                .thenReturn(List.of());

        PageRequest<CinemaRevenueField> pageRequest = new PageRequest<>();
        pageRequest.setPage(1);
        pageRequest.setSize(10);

        CinemaRevenueReportRequest request = CinemaRevenueReportRequest.builder()
                .dateRange(DateRange.builder().to(to).build())
                .pageRequest(pageRequest)
                .build();

        CinemaRevenueReportResponse response = paymentSessionService.getAllCinemaRevenueReport(request);

        assertEquals(null, response.from());
        assertEquals(to, response.to());
        verify(paymentTransactionRepositoryImpl).findAllForRevenueReport(
                anyCollection(),
                isNull(),
                isNull(),
                eq(to));
    }

    @Test
    void getAllCinemaRevenueReport_shouldRejectInvalidDateRange() {
        UUID cinema1 = UUID.randomUUID();
        LocalDateTime from = LocalDateTime.of(2026, 5, 29, 18, 0);
        LocalDateTime to = LocalDateTime.of(2026, 5, 29, 9, 0);

        PageRequest<CinemaRevenueField> pageRequest = new PageRequest<>();
        pageRequest.setPage(1);
        pageRequest.setSize(10);

        CinemaRevenueReportRequest request = CinemaRevenueReportRequest.builder()
                .dateRange(DateRange.builder().from(from).to(to).build())
                .pageRequest(pageRequest)
                .build();

        BusinessException exception = assertThrows(BusinessException.class,
                () -> paymentSessionService.getAllCinemaRevenueReport(request));

        assertEquals("4015", exception.getErrorCode().getCode());
        assertEquals("Ngày kết thúc phải lớn hơn hoặc bằng ngày bắt đầu", exception.getMessage());
        verify(paymentTransactionRepositoryImpl, never()).findAllForRevenueReport(
                anyCollection(),
                any(),
                any(),
                any());
    }

    @Test
    void searchFilmRevenueReport_shouldAllowAdminAndAggregateByFilmAcrossCinemas() {
        UUID cinema1 = UUID.randomUUID();
        UUID cinema2 = UUID.randomUUID();
        UUID film1 = UUID.randomUUID();
        UUID film2 = UUID.randomUUID();

        when(httpRequest.getHeader(com.cinema.http.HeaderNames.X_USER_ROLE))
                .thenReturn(HeaderNames.ROLE_ADMIN);
        when(cinemaGrpcClient.getAllActiveCinemas()).thenReturn(List.of(
                new CinemaGrpcClient.CinemaSummary(cinema1, "Cinema 1"),
                new CinemaGrpcClient.CinemaSummary(cinema2, "Cinema 2")));
        when(filmGrpcClient.getFilmMetadataByIds(anyCollection())).thenReturn(Map.of(
                film1, new FilmMetadata("Film One", "Director One"),
                film2, new FilmMetadata("Film Two", "Director Two")));

        PaymentTransaction tx1 = buildTransaction(cinema1, film1, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 9, 0), null,
                BigDecimal.valueOf(100000), BigDecimal.ZERO, BigDecimal.ZERO,
                null, null);
        PaymentTransaction tx2 = buildTransaction(cinema2, film1, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 10, 0), null,
                BigDecimal.valueOf(200000), BigDecimal.ZERO, BigDecimal.ZERO,
                null, null);
        PaymentTransaction tx3 = buildTransaction(cinema1, film2, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 11, 0), null,
                BigDecimal.valueOf(50000), BigDecimal.ZERO, BigDecimal.ZERO,
                null, null);

        when(paymentTransactionRepositoryImpl.findAllForRevenueReport(
                anyCollection(),
                anyCollection(),
                any(),
                any()))
                .thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked")
                    List<UUID> cinemaIds = (List<UUID>) invocation.getArgument(0);
                    @SuppressWarnings("unchecked")
                    List<UUID> filmIds = (List<UUID>) invocation.getArgument(1);
                    return List.of(tx1, tx2, tx3).stream()
                            .filter(tx -> cinemaIds.contains(tx.getCinemaId()))
                            .filter(tx -> filmIds == null || filmIds.isEmpty() || filmIds.contains(tx.getFilmId()))
                            .toList();
                });

        PageRequest<FilmRevenueField> pageRequest = new PageRequest<>();
        pageRequest.setPage(1);
        pageRequest.setSize(10);

        FilmRevenueReportRequest request = FilmRevenueReportRequest.builder()
                .cinemaIds(List.of(cinema1, cinema2))
                .filmIds(List.of(film1, film2))
                .pageRequest(pageRequest)
                .build();

        FilmRevenueReportResponse response = paymentSessionService.searchFilmRevenueReport(request, httpRequest);

        ArgumentCaptor<List<UUID>> cinemaIdsCaptor = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<UUID>> filmIdsCaptor = ArgumentCaptor.forClass(List.class);
        verify(paymentTransactionRepositoryImpl).findAllForRevenueReport(
                cinemaIdsCaptor.capture(),
                filmIdsCaptor.capture(),
                any(),
                any());

        assertEquals(List.of(cinema1, cinema2), cinemaIdsCaptor.getValue());
        assertEquals(List.of(film1, film2), filmIdsCaptor.getValue());
        assertEquals(2L, response.totalElements());
        assertEquals(2, response.items().size());
        assertEquals(film1, response.items().get(0).filmId());
        assertEquals("Film One", response.items().get(0).filmName());
        assertEquals("Director One", response.items().get(0).director());
        assertEquals(2L, response.items().get(0).cinemaCount());
        assertEquals(2L, response.items().get(0).paidCount());
        assertEquals(2L, response.items().get(0).totalTransactions());
        assertEquals(BigDecimal.valueOf(300000), response.items().get(0).paidAmount());
        assertEquals(film2, response.items().get(1).filmId());
        assertEquals(1L, response.items().get(1).cinemaCount());
    }

    @Test
    void searchFilmRevenueReport_shouldRestrictStaffScopeAndIntersectRequestedCinemaIds() {
        UUID cinema1 = UUID.randomUUID();
        UUID cinema2 = UUID.randomUUID();
        UUID film1 = UUID.randomUUID();
        UUID film2 = UUID.randomUUID();
        UUID requesterId = UUID.randomUUID();

        when(httpRequest.getHeader(com.cinema.http.HeaderNames.X_USER_ROLE))
                .thenReturn(HeaderNames.ROLE_STAFF);
        when(httpRequest.getHeader(com.cinema.http.HeaderNames.X_USER_ID))
                .thenReturn(requesterId.toString());
        when(cinemaGrpcClient.getCinemasByUserId(requesterId, HeaderNames.ROLE_STAFF)).thenReturn(List.of(
                new CinemaGrpcClient.CinemaSummary(cinema1, "Cinema 1")));
        when(filmGrpcClient.getFilmMetadataByIds(anyCollection())).thenReturn(Map.of(
                film1, new FilmMetadata("Film One", "Director One")));

        PaymentTransaction tx1 = buildTransaction(cinema1, film1, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 9, 0), null,
                BigDecimal.valueOf(100000), BigDecimal.ZERO, BigDecimal.ZERO,
                null, null);
        PaymentTransaction tx2 = buildTransaction(cinema2, film1, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 10, 0), null,
                BigDecimal.valueOf(200000), BigDecimal.ZERO, BigDecimal.ZERO,
                null, null);
        PaymentTransaction tx3 = buildTransaction(cinema1, film2, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 11, 0), null,
                BigDecimal.valueOf(50000), BigDecimal.ZERO, BigDecimal.ZERO,
                null, null);

        when(paymentTransactionRepositoryImpl.findAllForRevenueReport(
                anyCollection(),
                anyCollection(),
                any(),
                any()))
                .thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked")
                    List<UUID> cinemaIds = (List<UUID>) invocation.getArgument(0);
                    @SuppressWarnings("unchecked")
                    List<UUID> filmIds = (List<UUID>) invocation.getArgument(1);
                    return List.of(tx1, tx2, tx3).stream()
                            .filter(tx -> cinemaIds.contains(tx.getCinemaId()))
                            .filter(tx -> filmIds == null || filmIds.isEmpty() || filmIds.contains(tx.getFilmId()))
                            .toList();
                });

        PageRequest<FilmRevenueField> pageRequest = new PageRequest<>();
        pageRequest.setPage(1);
        pageRequest.setSize(10);

        FilmRevenueReportRequest request = FilmRevenueReportRequest.builder()
                .cinemaIds(List.of(cinema1, cinema2))
                .filmIds(List.of(film1))
                .pageRequest(pageRequest)
                .build();

        FilmRevenueReportResponse response = paymentSessionService.searchFilmRevenueReport(request, httpRequest);

        ArgumentCaptor<List<UUID>> cinemaIdsCaptor = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<UUID>> filmIdsCaptor = ArgumentCaptor.forClass(List.class);
        verify(paymentTransactionRepositoryImpl).findAllForRevenueReport(
                cinemaIdsCaptor.capture(),
                filmIdsCaptor.capture(),
                any(),
                any());

        assertEquals(List.of(cinema1), cinemaIdsCaptor.getValue());
        assertEquals(List.of(film1), filmIdsCaptor.getValue());
        assertEquals(1, response.items().size());
        assertEquals(film1, response.items().get(0).filmId());
        assertEquals(1L, response.items().get(0).cinemaCount());
        assertEquals(BigDecimal.valueOf(100000), response.items().get(0).paidAmount());
    }

    @Test
    void exportFilmRevenueReport_shouldUseSelectedFilmIdsAndFilmHeaders() throws Exception {
        UUID cinema1 = UUID.randomUUID();
        UUID cinema2 = UUID.randomUUID();
        UUID film1 = UUID.randomUUID();
        UUID film2 = UUID.randomUUID();

        when(httpRequest.getHeader(com.cinema.http.HeaderNames.X_USER_ROLE))
                .thenReturn(HeaderNames.ROLE_ADMIN);
        when(cinemaGrpcClient.getAllActiveCinemas()).thenReturn(List.of(
                new CinemaGrpcClient.CinemaSummary(cinema1, "Cinema 1"),
                new CinemaGrpcClient.CinemaSummary(cinema2, "Cinema 2")));
        when(filmGrpcClient.getFilmMetadataByIds(anyCollection())).thenReturn(Map.of(
                film1, new FilmMetadata("Film One", "Director One"),
                film2, new FilmMetadata("Film Two", "Director Two")));

        PaymentTransaction tx1 = buildTransaction(cinema1, film1, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 9, 0), null,
                BigDecimal.valueOf(100000), BigDecimal.ZERO, BigDecimal.ZERO,
                null, null);
        PaymentTransaction tx2 = buildTransaction(cinema2, film2, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 10, 0), null,
                BigDecimal.valueOf(200000), BigDecimal.ZERO, BigDecimal.ZERO,
                null, null);

        when(paymentTransactionRepositoryImpl.findAllForRevenueReport(
                anyCollection(),
                anyCollection(),
                any(),
                any()))
                .thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked")
                    List<UUID> cinemaIds = (List<UUID>) invocation.getArgument(0);
                    @SuppressWarnings("unchecked")
                    List<UUID> filmIds = (List<UUID>) invocation.getArgument(1);
                    return List.of(tx1, tx2).stream()
                            .filter(tx -> cinemaIds.contains(tx.getCinemaId()))
                            .filter(tx -> filmIds == null || filmIds.isEmpty() || filmIds.contains(tx.getFilmId()))
                            .toList();
                });

        PageRequest<FilmRevenueField> pageRequest = new PageRequest<>();
        pageRequest.setPage(1);
        pageRequest.setSize(10);

        FilmRevenueReportRequest request = FilmRevenueReportRequest.builder()
                .cinemaIds(List.of(cinema1, cinema2))
                .filmIds(List.of(film1, film2))
                .selectedIds(List.of(film2))
                .pageRequest(pageRequest)
                .build();

        byte[] file = paymentSessionService.exportFilmRevenueReport(request, httpRequest);

        try (org.apache.poi.xssf.usermodel.XSSFWorkbook workbook =
                     new org.apache.poi.xssf.usermodel.XSSFWorkbook(new ByteArrayInputStream(file))) {
            org.apache.poi.ss.usermodel.Sheet sheet = workbook.getSheetAt(0);
            assertEquals("BÁO CÁO DOANH THU THEO PHIM", sheet.getRow(0).getCell(0).getStringCellValue());
            assertEquals("Mã phim", sheet.getRow(1).getCell(0).getStringCellValue());
            assertEquals("Tên phim", sheet.getRow(1).getCell(1).getStringCellValue());
            assertEquals("Số rạp", sheet.getRow(1).getCell(2).getStringCellValue());
            assertEquals("Tổng giao dịch", sheet.getRow(1).getCell(3).getStringCellValue());
            assertEquals("Số giao dịch đã thanh toán", sheet.getRow(1).getCell(4).getStringCellValue());
            assertEquals("Số giao dịch đã hoàn tiền", sheet.getRow(1).getCell(5).getStringCellValue());
            assertEquals("Tiền đã thu", sheet.getRow(1).getCell(6).getStringCellValue());
            assertEquals(2, sheet.getLastRowNum());
            assertEquals(film2.toString(), sheet.getRow(2).getCell(0).getStringCellValue());
            assertEquals("Film Two", sheet.getRow(2).getCell(1).getStringCellValue());
            assertEquals(1d, sheet.getRow(2).getCell(2).getNumericCellValue());
            assertEquals(1d, sheet.getRow(2).getCell(3).getNumericCellValue());
            assertEquals(1d, sheet.getRow(2).getCell(4).getNumericCellValue());
            assertEquals(0d, sheet.getRow(2).getCell(5).getNumericCellValue());
            assertEquals(200000d, sheet.getRow(2).getCell(6).getNumericCellValue());
        }
    }

    @Test
    void exportFilmRevenueReport_shouldIgnorePageSizeAndExportAllRows() throws Exception {
        UUID cinema1 = UUID.randomUUID();
        UUID cinema2 = UUID.randomUUID();
        UUID film1 = UUID.randomUUID();
        UUID film2 = UUID.randomUUID();
        UUID film3 = UUID.randomUUID();

        when(httpRequest.getHeader(com.cinema.http.HeaderNames.X_USER_ROLE))
                .thenReturn(HeaderNames.ROLE_ADMIN);
        when(cinemaGrpcClient.getAllActiveCinemas()).thenReturn(List.of(
                new CinemaGrpcClient.CinemaSummary(cinema1, "Cinema 1"),
                new CinemaGrpcClient.CinemaSummary(cinema2, "Cinema 2")));
        when(filmGrpcClient.getFilmMetadataByIds(anyCollection())).thenReturn(Map.of(
                film1, new FilmMetadata("Film One", "Director C"),
                film2, new FilmMetadata("Film Two", "Director A"),
                film3, new FilmMetadata("Film Three", "Director B")));

        PaymentTransaction tx1 = buildTransaction(cinema1, film1, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 9, 0), null,
                BigDecimal.valueOf(200000), BigDecimal.ZERO, BigDecimal.ZERO,
                null, null);
        PaymentTransaction tx2 = buildTransaction(cinema2, film2, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 10, 0), null,
                BigDecimal.valueOf(200000), BigDecimal.ZERO, BigDecimal.ZERO,
                null, null);
        PaymentTransaction tx3 = buildTransaction(cinema1, film3, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 11, 0), null,
                BigDecimal.valueOf(200000), BigDecimal.ZERO, BigDecimal.ZERO,
                null, null);

        when(paymentTransactionRepositoryImpl.findAllForRevenueReport(
                anyCollection(),
                anyCollection(),
                any(),
                any()))
                .thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked")
                    List<UUID> cinemaIds = (List<UUID>) invocation.getArgument(0);
                    @SuppressWarnings("unchecked")
                    List<UUID> filmIds = (List<UUID>) invocation.getArgument(1);
                    return List.of(tx1, tx2, tx3).stream()
                            .filter(tx -> cinemaIds.contains(tx.getCinemaId()))
                            .filter(tx -> filmIds == null || filmIds.isEmpty() || filmIds.contains(tx.getFilmId()))
                            .toList();
                });

        PageRequest<FilmRevenueField> pageRequest = new PageRequest<>();
        pageRequest.setPage(1);
        pageRequest.setSize(1);

        FilmRevenueReportRequest request = FilmRevenueReportRequest.builder()
                .cinemaIds(List.of(cinema1, cinema2))
                .filmIds(List.of(film1, film2, film3))
                .pageRequest(pageRequest)
                .build();

        byte[] file = paymentSessionService.exportFilmRevenueReport(request, httpRequest);

        try (org.apache.poi.xssf.usermodel.XSSFWorkbook workbook =
                     new org.apache.poi.xssf.usermodel.XSSFWorkbook(new ByteArrayInputStream(file))) {
            org.apache.poi.ss.usermodel.Sheet sheet = workbook.getSheetAt(0);
            assertEquals("BÁO CÁO DOANH THU THEO PHIM", sheet.getRow(0).getCell(0).getStringCellValue());
            assertEquals(4, sheet.getLastRowNum());
            assertEquals(film1.toString(), sheet.getRow(2).getCell(0).getStringCellValue());
            assertEquals(film2.toString(), sheet.getRow(3).getCell(0).getStringCellValue());
            assertEquals(film3.toString(), sheet.getRow(4).getCell(0).getStringCellValue());
        }
    }

    @Test
    void searchFilmRevenueReport_shouldFilterSortAndKeywordByDirector() {
        UUID cinema1 = UUID.randomUUID();
        UUID cinema2 = UUID.randomUUID();
        UUID film1 = UUID.randomUUID();
        UUID film2 = UUID.randomUUID();
        UUID film3 = UUID.randomUUID();

        when(httpRequest.getHeader(com.cinema.http.HeaderNames.X_USER_ROLE))
                .thenReturn(HeaderNames.ROLE_ADMIN);
        when(cinemaGrpcClient.getAllActiveCinemas()).thenReturn(List.of(
                new CinemaGrpcClient.CinemaSummary(cinema1, "Cinema 1"),
                new CinemaGrpcClient.CinemaSummary(cinema2, "Cinema 2")));
        when(filmGrpcClient.getFilmMetadataByIds(anyCollection())).thenReturn(Map.of(
                film1, new FilmMetadata("Film One", "Christopher Nolan"),
                film2, new FilmMetadata("Film Two", "Victor Vu"),
                film3, new FilmMetadata("Film Three", "Christopher Nolan")));

        PaymentTransaction tx1 = buildTransaction(cinema1, film1, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 9, 0), null,
                BigDecimal.valueOf(100000), BigDecimal.ZERO, BigDecimal.ZERO,
                null, null);
        PaymentTransaction tx2 = buildTransaction(cinema2, film2, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 10, 0), null,
                BigDecimal.valueOf(200000), BigDecimal.ZERO, BigDecimal.ZERO,
                null, null);
        PaymentTransaction tx3 = buildTransaction(cinema1, film3, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 11, 0), null,
                BigDecimal.valueOf(150000), BigDecimal.ZERO, BigDecimal.ZERO,
                null, null);

        when(paymentTransactionRepositoryImpl.findAllForRevenueReport(
                anyCollection(),
                anyCollection(),
                any(),
                any()))
                .thenReturn(List.of(tx1, tx2, tx3));

        PageRequest<FilmRevenueField> pageRequest = new PageRequest<>();
        pageRequest.setPage(1);
        pageRequest.setSize(10);
        pageRequest.setKeyword("nolan");
        pageRequest.setFilterBy(List.of(
                FilterField.<FilmRevenueField>builder()
                        .field(FilmRevenueField.DIRECTOR)
                        .operator("EQ")
                        .value("Christopher Nolan")
                        .build()));
        pageRequest.setSortBy(List.of(
                SortField.<FilmRevenueField>builder()
                        .field(FilmRevenueField.DIRECTOR)
                        .direction("ASC")
                        .build(),
                SortField.<FilmRevenueField>builder()
                        .field(FilmRevenueField.FILM_NAME)
                        .direction("DESC")
                        .build()));

        FilmRevenueReportRequest request = FilmRevenueReportRequest.builder()
                .cinemaIds(List.of(cinema1, cinema2))
                .filmIds(List.of(film1, film2, film3))
                .pageRequest(pageRequest)
                .build();

        FilmRevenueReportResponse response = paymentSessionService.searchFilmRevenueReport(request, httpRequest);

        assertEquals(2L, response.totalElements());
        assertEquals(2, response.items().size());
        assertEquals(film3, response.items().get(0).filmId());
        assertEquals("Christopher Nolan", response.items().get(0).director());
        assertEquals(film1, response.items().get(1).filmId());
        assertEquals("Christopher Nolan", response.items().get(1).director());
    }

    @Test
    void exportFilmRevenueReport_shouldApplyDirectorFilterFromPageRequest() throws Exception {
        UUID cinema1 = UUID.randomUUID();
        UUID cinema2 = UUID.randomUUID();
        UUID film1 = UUID.randomUUID();
        UUID film2 = UUID.randomUUID();

        when(httpRequest.getHeader(com.cinema.http.HeaderNames.X_USER_ROLE))
                .thenReturn(HeaderNames.ROLE_ADMIN);
        when(cinemaGrpcClient.getAllActiveCinemas()).thenReturn(List.of(
                new CinemaGrpcClient.CinemaSummary(cinema1, "Cinema 1"),
                new CinemaGrpcClient.CinemaSummary(cinema2, "Cinema 2")));
        when(filmGrpcClient.getFilmMetadataByIds(anyCollection())).thenReturn(Map.of(
                film1, new FilmMetadata("Film One", "Christopher Nolan"),
                film2, new FilmMetadata("Film Two", "Victor Vu")));

        PaymentTransaction tx1 = buildTransaction(cinema1, film1, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 9, 0), null,
                BigDecimal.valueOf(100000), BigDecimal.ZERO, BigDecimal.ZERO,
                null, null);
        PaymentTransaction tx2 = buildTransaction(cinema2, film2, PaymentTransactionStatus.PAID,
                LocalDateTime.of(2026, 5, 29, 10, 0), null,
                BigDecimal.valueOf(200000), BigDecimal.ZERO, BigDecimal.ZERO,
                null, null);

        when(paymentTransactionRepositoryImpl.findAllForRevenueReport(
                anyCollection(),
                anyCollection(),
                any(),
                any()))
                .thenReturn(List.of(tx1, tx2));

        PageRequest<FilmRevenueField> pageRequest = new PageRequest<>();
        pageRequest.setPage(1);
        pageRequest.setSize(10);
        pageRequest.setFilterBy(List.of(
                FilterField.<FilmRevenueField>builder()
                        .field(FilmRevenueField.DIRECTOR)
                        .operator("LIKE")
                        .value("nolan")
                        .build()));

        FilmRevenueReportRequest request = FilmRevenueReportRequest.builder()
                .cinemaIds(List.of(cinema1, cinema2))
                .filmIds(List.of(film1, film2))
                .pageRequest(pageRequest)
                .build();

        byte[] file = paymentSessionService.exportFilmRevenueReport(request, httpRequest);

        try (org.apache.poi.xssf.usermodel.XSSFWorkbook workbook =
                     new org.apache.poi.xssf.usermodel.XSSFWorkbook(new ByteArrayInputStream(file))) {
            org.apache.poi.ss.usermodel.Sheet sheet = workbook.getSheetAt(0);
        assertEquals(3, sheet.getLastRowNum());
        assertTrue(List.of(
                        sheet.getRow(1).getCell(1).getStringCellValue(),
                        sheet.getRow(2).getCell(1).getStringCellValue(),
                        sheet.getRow(3).getCell(1).getStringCellValue())
                .contains("Film One"));
        }
    }

    @Test
    void handleMomoReturn_shouldMarkPaidAndConfirmBooking() {
        String orderId = "PAY-" + UUID.randomUUID();
        PaymentTransaction transaction = buildPendingTransaction(orderId, BigDecimal.valueOf(200000));
        transaction.setLoyaltyPointsUsed(20000L);
        transaction.setLoyaltyPointsEarned(180L);
        MomoIpnRequest request = buildSignedMomoRequest(orderId, 200000L, 0, "Successful.", 123456789L);

        when(momoGatewayProperties.getAccessKey()).thenReturn("access-key");
        when(momoGatewayProperties.getSecretKey()).thenReturn("secret-key");
        when(paymentTransactionRepository.findByOrderInvoiceNumber(orderId)).thenReturn(Optional.of(transaction));
        when(paymentTransactionRepository.save(any(PaymentTransaction.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        PaymentSessionService.WebhookProcessingResult result = paymentSessionService.handleMomoReturn(request);

        assertEquals(org.springframework.http.HttpStatus.NO_CONTENT, result.status());
        assertEquals(PaymentTransactionStatus.PAID, transaction.getStatus());
        assertEquals("123456789", transaction.getProviderRef());
        verify(bookingGrpcClient, times(1)).confirmBookingPayment(
                transaction.getBookingId(),
                transaction.getAmount(),
                transaction.getPaymentMethod(),
                transaction.getProviderRef(),
                transaction.getOrderInvoiceNumber(),
                20000L,
                180L, transaction.getId());
        verify(paymentLoyaltyOutboxService).enqueueIfNeeded(transaction, "webhook");
    }

    @Test
    void handleMomoReturn_shouldIgnoreDuplicateEvent() {
        String orderId = "PAY-" + UUID.randomUUID();
        PaymentTransaction transaction = buildPendingTransaction(orderId, BigDecimal.valueOf(150000));
        MomoIpnRequest request = buildSignedMomoRequest(orderId, 150000L, 0, "Successful.", 333444555L);

        when(momoGatewayProperties.getAccessKey()).thenReturn("access-key");
        when(momoGatewayProperties.getSecretKey()).thenReturn("secret-key");
        when(paymentTransactionRepository.findByOrderInvoiceNumber(orderId)).thenReturn(Optional.of(transaction));
        when(paymentTransactionRepository.save(any(PaymentTransaction.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        PaymentSessionService.WebhookProcessingResult first = paymentSessionService.handleMomoReturn(request);
        PaymentSessionService.WebhookProcessingResult second = paymentSessionService.handleMomoReturn(request);

        assertEquals(org.springframework.http.HttpStatus.NO_CONTENT, first.status());
        assertEquals(org.springframework.http.HttpStatus.NO_CONTENT, second.status());
        verify(bookingGrpcClient, times(1)).confirmBookingPayment(
                transaction.getBookingId(),
                transaction.getAmount(),
                transaction.getPaymentMethod(),
                transaction.getProviderRef(),
                transaction.getOrderInvoiceNumber(),
                0L,
                150L, transaction.getId());
    }

    @Test
    void completeSession_shouldRejectWhenPromotionAlreadyUsedByUser() {
        UUID bookingId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID promotionId = UUID.randomUUID();

        PaymentTransaction transaction = buildPendingTransaction("PAY-" + UUID.randomUUID(), BigDecimal.valueOf(200000));
        transaction.setBookingId(bookingId);
        transaction.setUserId(userId);
        transaction.setPromotionCode("ONCEONLY");
        transaction.setPromotionName("One time promo");
        transaction.setPromotionDiscountAmount(BigDecimal.valueOf(20000));

        PaymentTransactionPromotion snapshot = buildTransactionPromotion(transaction.getId(), promotionId, "ONCEONLY");
        Promotion promotion = buildPromotion(promotionId, "ONCEONLY");

        when(paymentTransactionRepository.findFirstByBookingIdOrderByTimeCreatedDesc(bookingId))
                .thenReturn(Optional.of(transaction));
        when(paymentTransactionPromotionRepository.findAllByPaymentTransactionIdOrderByApplyOrderAsc(transaction.getId()))
                .thenReturn(List.of(snapshot));
        when(promotionRepository.findByIdForUpdate(promotionId)).thenReturn(Optional.of(promotion));
        when(paymentTransactionPromotionRepository.existsReachedPaidUsageByPromotionIdAndUserId(promotionId, userId))
                .thenReturn(true);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> paymentSessionService.completeSession(bookingId, userId, HeaderNames.ROLE_CUSTOMER));

        assertEquals(ErrorCode.BAD_REQUEST, exception.getErrorCode());
        verify(bookingGrpcClient, never()).confirmBookingPayment(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void handleMomoReturn_shouldRejectWhenPromotionUsageLimitReached() {
        UUID promotionId = UUID.randomUUID();
        PaymentTransaction transaction = buildPendingTransaction("PAY-" + UUID.randomUUID(), BigDecimal.valueOf(200000));
        transaction.setPromotionCode("LIMITED");
        transaction.setPromotionName("Limited promo");
        transaction.setPromotionDiscountAmount(BigDecimal.valueOf(20000));
        PaymentTransactionPromotion snapshot = buildTransactionPromotion(transaction.getId(), promotionId, "LIMITED");
        Promotion promotion = buildPromotion(promotionId, "LIMITED");
        promotion.setMaxUsageCount(1);
        MomoIpnRequest request = buildSignedMomoRequest(transaction.getOrderInvoiceNumber(), 200000L, 0, "Successful.", 123456789L);

        when(momoGatewayProperties.getAccessKey()).thenReturn("access-key");
        when(momoGatewayProperties.getSecretKey()).thenReturn("secret-key");
        when(paymentTransactionRepository.findByOrderInvoiceNumber(transaction.getOrderInvoiceNumber()))
                .thenReturn(Optional.of(transaction));
        when(paymentTransactionPromotionRepository.findAllByPaymentTransactionIdOrderByApplyOrderAsc(transaction.getId()))
                .thenReturn(List.of(snapshot));
        when(promotionRepository.findByIdForUpdate(promotionId)).thenReturn(Optional.of(promotion));
        when(paymentTransactionPromotionRepository.countReachedPaidUsageByPromotionId(promotionId)).thenReturn(1L);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> paymentSessionService.handleMomoReturn(request));

        assertEquals(ErrorCode.BAD_REQUEST, exception.getErrorCode());
        verify(bookingGrpcClient, never()).confirmBookingPayment(any(), any(), any(), any(), any(), any(), any(), any());
    }

    private PaymentTransaction buildPendingTransaction(String orderId, BigDecimal amount) {
        PaymentTransaction transaction = new PaymentTransaction();
        transaction.setId(UUID.randomUUID());
        transaction.setBookingId(UUID.randomUUID());
        transaction.setShowtimeId(UUID.randomUUID());
        transaction.setCinemaId(UUID.randomUUID());
        transaction.setFilmId(UUID.randomUUID());
        transaction.setUserId(UUID.randomUUID());
        transaction.setAmount(amount.setScale(0));
        transaction.setCurrency("VND");
        transaction.setPaymentMethod("MOMO_QR");
        transaction.setOrderInvoiceNumber(orderId);
        transaction.setStatus(PaymentTransactionStatus.PENDING);
        transaction.setExpiresAt(LocalDateTime.now().plusMinutes(15));
        return transaction;
    }

    private MomoIpnRequest buildSignedMomoRequest(String orderId, Long amount, Integer resultCode, String message, Long transId) {
        String requestId = orderId;
        String orderInfo = "CinemaStar booking test";
        String orderType = "momo_wallet";
        String partnerCode = "MOMO";
        String payType = "qr";
        String extraData = "";
        long responseTime = System.currentTimeMillis();
        String signatureBase = String.join("&",
                "accessKey=access-key",
                "amount=" + amount,
                "extraData=" + extraData,
                "message=" + message,
                "orderId=" + orderId,
                "orderInfo=" + orderInfo,
                "orderType=" + orderType,
                "partnerCode=" + partnerCode,
                "payType=" + payType,
                "requestId=" + requestId,
                "responseTime=" + responseTime,
                "resultCode=" + resultCode,
                "transId=" + transId);
        String signature = hmacSha256Hex(signatureBase, "secret-key");
        return new MomoIpnRequest(
                partnerCode,
                orderId,
                requestId,
                amount,
                orderInfo,
                orderType,
                transId,
                resultCode,
                message,
                payType,
                responseTime,
                extraData,
                signature);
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
            throw new RuntimeException(ex);
        }
    }

    private PaymentTransaction buildTransaction(
            UUID cinemaId,
            UUID filmId,
            PaymentTransactionStatus status,
            LocalDateTime paidAt,
            LocalDateTime refundedAt,
            BigDecimal amount,
            BigDecimal refundAmount,
            BigDecimal promotionDiscountAmount,
            String promotionCode,
            String promotionName) {
        PaymentTransaction transaction = new PaymentTransaction();
        transaction.setId(UUID.randomUUID());
        transaction.setBookingId(UUID.randomUUID());
        transaction.setShowtimeId(UUID.randomUUID());
        transaction.setCinemaId(cinemaId);
        transaction.setFilmId(filmId);
        transaction.setUserId(UUID.randomUUID());
        transaction.setAmount(amount);
        transaction.setTicketSubtotalSnapshot(amount);
        transaction.setProductSubtotalSnapshot(BigDecimal.ZERO);
        transaction.setCurrency("VND");
        transaction.setPaymentMethod("MOMO_QR");
        transaction.setOrderInvoiceNumber("INV-" + UUID.randomUUID());
        transaction.setPayUrl("https://momo.example.com/pay");
        transaction.setCheckoutPayloadJson("{}");
        transaction.setStatus(status);
        transaction.setExpiresAt(LocalDateTime.now().plusHours(1));
        transaction.setPaidAt(paidAt);
        transaction.setRefundedAt(refundedAt);
        transaction.setRefundAmount(refundAmount);
        transaction.setPromotionCode(promotionCode);
        transaction.setPromotionName(promotionName);
        transaction.setPromotionDiscountAmount(promotionDiscountAmount);
        return transaction;
    }

    private void stubSuccessfulCheckout() {
        when(paymentTransactionRepository.saveAndFlush(any(PaymentTransaction.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(vnpayPaymentGateway.openCheckout(any(PaymentTransaction.class), any(), any()))
                .thenReturn(CheckoutResponse.builder()
                        .payUrl("https://sandbox.vnpayment.vn/paymentv2/vpcpay.html")
                        .build());
    }

    private BookingGrpcClient.BookingPaymentContext buildBookingContext(
            UUID bookingId,
            UUID cinemaId,
            UUID userId,
            String bookingStatus,
            String paymentStatus) {
        return buildBookingContext(bookingId, cinemaId, userId, bookingStatus, paymentStatus,
                LocalDateTime.now().plusMinutes(30));
    }

    private BookingGrpcClient.BookingPaymentContext buildBookingContext(
            UUID bookingId,
            UUID cinemaId,
            UUID userId,
            String bookingStatus,
            String paymentStatus,
            LocalDateTime reservedUntil) {
        return new BookingGrpcClient.BookingPaymentContext(
                bookingId,
                UUID.randomUUID(),
                cinemaId,
                UUID.randomUUID(),
                userId,
                BigDecimal.valueOf(180000),
                reservedUntil,
                bookingStatus,
                paymentStatus,
                BigDecimal.valueOf(150000),
                BigDecimal.valueOf(30000),
                null,
                null,
                null,
                BigDecimal.ZERO,
                BigDecimal.valueOf(180000),
                0L,
                0L);
    }

    private PaymentTransaction buildReusableTransaction(UUID bookingId, UUID userId) {
        PaymentTransaction transaction = new PaymentTransaction();
        transaction.setId(UUID.randomUUID());
        transaction.setBookingId(bookingId);
        transaction.setShowtimeId(UUID.randomUUID());
        transaction.setCinemaId(UUID.randomUUID());
        transaction.setFilmId(UUID.randomUUID());
        transaction.setUserId(userId);
        transaction.setAmount(BigDecimal.valueOf(180000).setScale(0));
        transaction.setTicketSubtotalSnapshot(BigDecimal.valueOf(150000).setScale(0));
        transaction.setProductSubtotalSnapshot(BigDecimal.valueOf(30000).setScale(0));
        transaction.setCurrency("VND");
        transaction.setPaymentMethod("MOMO_QR");
        transaction.setOrderInvoiceNumber("INV-" + UUID.randomUUID());
        transaction.setStatus(PaymentTransactionStatus.PAID);
        transaction.setExpiresAt(LocalDateTime.now().plusMinutes(15));
        transaction.setCheckoutPayloadJson("{}");
        return transaction;
    }

    private Promotion buildPromotion(UUID promotionId, String code) {
        Promotion promotion = new Promotion();
        promotion.setId(promotionId);
        promotion.setCode(code);
        promotion.setName("CinemaStar 10%");
        promotion.setDiscountType(PromotionDiscountType.PERCENT);
        promotion.setDiscountValue(BigDecimal.TEN);
        promotion.setStatus(PromotionStatus.ACTIVE);
        promotion.setIsDeleted(false);
        return promotion;
    }

    private PaymentTransactionPromotion buildTransactionPromotion(UUID paymentTransactionId,
                                                                   UUID promotionId,
                                                                   String promotionCode) {
        PaymentTransactionPromotion snapshot = new PaymentTransactionPromotion();
        snapshot.setPaymentTransactionId(paymentTransactionId);
        snapshot.setPromotionId(promotionId);
        snapshot.setPromotionCode(promotionCode);
        snapshot.setPromotionName("CinemaStar 10%");
        snapshot.setDiscountAmount(BigDecimal.valueOf(18000).setScale(0));
        snapshot.setApplyOrder(1);
        return snapshot;
    }
}
