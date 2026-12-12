package com.cinema.booking_service.grpc;

import com.cinema.booking_service.enums.BookingStatus;
import com.cinema.booking_service.messaging.BookingOutboxEntry;
import com.cinema.booking_service.messaging.BookingOutboxRepository;
import com.cinema.messaging.BookingConfirmedEvent;
import com.cinema.booking_service.services.TicketCheckInService;
import com.cinema.messaging.PaymentSucceededEvent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Instant;
import com.cinema.booking_service.enums.PaymentStatus;
import com.cinema.booking_service.repository.BookingRepository;
import com.cinema.booking_service.repository.BookingSeatItemRepository;
import com.cinema.exception.BusinessException;
import com.cinema.exception.ErrorCode;
import com.cinema.grpc.booking.BookingInternalServiceGrpc;
import com.cinema.grpc.booking.BookingPaymentContextPayload;
import com.cinema.grpc.booking.CheckShowtimeBookedReply;
import com.cinema.grpc.booking.CheckShowtimeBookedRequest;
import com.cinema.grpc.booking.ConfirmBookingPaymentReply;
import com.cinema.grpc.booking.ConfirmBookingPaymentRequest;
import com.cinema.grpc.booking.GetSeatRuntimeStatesReply;
import com.cinema.grpc.booking.GetSeatRuntimeStatesRequest;
import com.cinema.grpc.booking.GetBookingPaymentContextReply;
import com.cinema.grpc.booking.GetBookingPaymentContextRequest;
import com.cinema.grpc.booking.CheckUserEligibleForReviewReply;
import com.cinema.grpc.booking.CheckUserEligibleForReviewRequest;
import com.cinema.grpc.booking.HasActiveBookingByShowtimeIdsReply;
import com.cinema.grpc.booking.HasActiveBookingByShowtimeIdsRequest;
import com.cinema.grpc.booking.SeatRuntimeStatePayload;
import com.cinema.grpc.booking.UpsertBookingPromotionSnapshotReply;
import com.cinema.grpc.booking.UpsertBookingPromotionSnapshotRequest;
import com.cinema.booking_service.entity.Booking;
import com.cinema.booking_service.services.SeatLockService;
import io.grpc.BindableService;
import io.grpc.stub.StreamObserver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@Slf4j
@RequiredArgsConstructor
public class BookingInternalGrpcService extends BookingInternalServiceGrpc.BookingInternalServiceImplBase
        implements BindableService {

    private final BookingRepository bookingRepository;
    private final BookingSeatItemRepository bookingSeatItemRepository;
    private final SeatLockService seatLockService;
    private final BookingOutboxRepository bookingOutboxRepository;
    private final TicketCheckInService ticketCheckInService;

    @Value("${cinema.booking-events.enabled:false}")
    private boolean bookingEventsEnabled;

    @Override
    public void getBookingPaymentContext(GetBookingPaymentContextRequest request,
                                         StreamObserver<GetBookingPaymentContextReply> responseObserver) {
        UUID bookingId;
        try {
            bookingId = UUID.fromString(request.getBookingId());
        } catch (IllegalArgumentException ex) {
            responseObserver.onNext(buildPaymentContextError(ErrorCode.INVALID_FORMAT));
            responseObserver.onCompleted();
            return;
        }

        try {
            log.info("BOOKING_CONTEXT_LOOKUP bookingId={}", bookingId);
            Booking booking = bookingRepository.findByIdAndIsDeletedFalse(bookingId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
            log.info(
                    "BOOKING_CONTEXT_READY bookingId={} userId={} showtimeId={} cinemaId={} bookingStatus={} paymentStatus={} reservedUntil={} finalAmount={} loyaltyPointsEarned={}",
                    booking.getId(),
                    booking.getUserId(),
                    booking.getShowtimeId(),
                    booking.getCinemaId(),
                    booking.getBookingStatus(),
                    booking.getPaymentStatus(),
                    booking.getReservedUntil(),
                    booking.getFinalAmount(),
                    booking.getLoyaltyPointsEarned());
            responseObserver.onNext(GetBookingPaymentContextReply.newBuilder()
                    .setSuccess(true)
                    .setMessage("Booking payment context fetched successfully")
                    .setBooking(toPaymentContextPayload(booking))
                    .build());
            responseObserver.onCompleted();
        } catch (BusinessException ex) {
            log.warn("BOOKING_CONTEXT_FAILED bookingId={} errorCode={} message={}",
                    bookingId,
                    ex.getErrorCode().name(),
                    ex.getMessage());
            responseObserver.onNext(GetBookingPaymentContextReply.newBuilder()
                    .setSuccess(false)
                    .setErrorKey(ex.getErrorCode().name())
                    .setMessage(ex.getMessage())
                    .build());
            responseObserver.onCompleted();
        } catch (Exception ex) {
            log.error("Unexpected gRPC error while fetching booking payment context", ex);
            responseObserver.onNext(GetBookingPaymentContextReply.newBuilder()
                    .setSuccess(false)
                    .setErrorKey(ErrorCode.INTERNAL_ERROR.name())
                    .setMessage(ErrorCode.INTERNAL_ERROR.getMessage())
                    .build());
            responseObserver.onCompleted();
        }
    }

    @Override
    @Transactional
    public void confirmBookingPayment(ConfirmBookingPaymentRequest request,
                                      StreamObserver<ConfirmBookingPaymentReply> responseObserver) {
        UUID bookingId;
        try {
            bookingId = UUID.fromString(request.getBookingId());
        } catch (IllegalArgumentException ex) {
            responseObserver.onNext(ConfirmBookingPaymentReply.newBuilder()
                    .setSuccess(false)
                    .setErrorKey(ErrorCode.INVALID_FORMAT.name())
                    .setMessage(ErrorCode.INVALID_FORMAT.getMessage())
                    .build());
            responseObserver.onCompleted();
            return;
        }

        BigDecimal transactionAmount;
        try {
            transactionAmount = new BigDecimal(request.getTransactionAmount().trim());
        } catch (Exception ex) {
            responseObserver.onNext(ConfirmBookingPaymentReply.newBuilder()
                    .setSuccess(false)
                    .setErrorKey(ErrorCode.INVALID_FORMAT.name())
                    .setMessage(ErrorCode.INVALID_FORMAT.getMessage())
                    .build());
            responseObserver.onCompleted();
            return;
        }

        try {
            Booking booking = bookingRepository.findLockedByIdAndIsDeletedFalse(bookingId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));

            UUID paymentId = request.getPaymentTransactionId().isBlank()
                    ? null : UUID.fromString(request.getPaymentTransactionId());
            if (isPaidBooking(booking)) {
                verifySamePayment(booking, paymentId);
                responseObserver.onNext(ConfirmBookingPaymentReply.newBuilder()
                        .setSuccess(true)
                        .setMessage("Booking payment already confirmed")
                        .setBooking(toPaymentContextPayload(booking))
                        .build());
                responseObserver.onCompleted();
                return;
            }
            ErrorCode error = validateConfirmation(booking, transactionAmount);
            if (error != null) {
                throw new BusinessException(error);
            }
            confirmLockedBooking(booking, paymentId, transactionAmount,
                    request.getLoyaltyPointsUsed(), request.getLoyaltyPointsEarned());
            ConfirmBookingPaymentReply reply = ConfirmBookingPaymentReply.newBuilder()
                    .setSuccess(true)
                    .setMessage("Booking payment confirmed successfully")
                    .setBooking(toPaymentContextPayload(booking))
                    .build();
            List<String> seatCodes = extractSeatCodes(booking.getSeatItems());
            Runnable respondAfterCommit = () -> {
                try {
                    seatLockService.releaseSeats(booking.getShowtimeId(), seatCodes);
                } catch (RuntimeException e) {
                    log.warn("Seat cache release failed after booking commit bookingId={}", bookingId, e);
                }
                responseObserver.onNext(reply);
                responseObserver.onCompleted();
            };
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        if (status == STATUS_COMMITTED) {
                            respondAfterCommit.run();
                        } else {
                            replyWithConfirmationError(responseObserver, ErrorCode.INTERNAL_ERROR);
                        }
                    }
                });
            } else {
                respondAfterCommit.run();
            }
        } catch (BusinessException ex) {
            responseObserver.onNext(ConfirmBookingPaymentReply.newBuilder()
                    .setSuccess(false)
                    .setErrorKey(ex.getErrorCode().name())
                    .setMessage(ex.getMessage())
                    .build());
            responseObserver.onCompleted();
        } catch (Exception ex) {
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            }
            log.error("Unexpected gRPC error while confirming booking payment", ex);
            replyWithConfirmationError(responseObserver, ErrorCode.INTERNAL_ERROR);
        }
    }

    @Transactional
    public void confirmFromPayment(PaymentSucceededEvent event) {
        bookingRepository.lockShowtimeSeatAllocation(event.showtimeId());
        Booking booking = bookingRepository.findLockedByIdAndIsDeletedFalse(event.bookingId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (!event.showtimeId().equals(booking.getShowtimeId())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }
        if (isPaidBooking(booking)) {
            verifySamePayment(booking, event.paymentTransactionId());
            return;
        }

        ErrorCode error = validateConfirmation(booking, event.paidAmount());
        String reason = event.confirmationError() != null ? event.confirmationError()
                : error == null ? null : error.name();
        if (reason != null) {
            booking.setTicketConfirmationFailure(reason);
            if (error == ErrorCode.BOOKING_EXPIRED) {
                booking.setBookingStatus(BookingStatus.EXPIRED);
            }
            log.warn("Payment received but ticket requires reconciliation bookingId={} transactionId={} reason={}",
                    booking.getId(), event.paymentTransactionId(), reason);
            return;
        }

        confirmLockedBooking(booking, event.paymentTransactionId(), event.paidAmount(),
                event.loyaltyPointsUsed(), event.loyaltyPointsEarned());
        // The Redis reservation keys expire on their existing TTL. The DB marks the seats sold.
    }

    private boolean isPaidBooking(Booking booking) {
        return booking.getBookingStatus() == BookingStatus.CONFIRMED
                && booking.getPaymentStatus() == PaymentStatus.PAID;
    }

    private void verifySamePayment(Booking booking, UUID paymentId) {
        UUID confirmedPaymentId = booking.getConfirmedPaymentTransactionId();
        if (confirmedPaymentId != null && !confirmedPaymentId.equals(paymentId)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }
    }

    private ErrorCode validateConfirmation(Booking booking, BigDecimal transactionAmount) {
        if (booking.getBookingStatus() == BookingStatus.CANCELLED) {
            return ErrorCode.BAD_REQUEST;
        }
        if (booking.getBookingStatus() == BookingStatus.EXPIRED || booking.getReservedUntil() == null
                || !booking.getReservedUntil().isAfter(LocalDateTime.now())) {
            return ErrorCode.BOOKING_EXPIRED;
        }
        if (resolvePayableAmount(booking).compareTo(transactionAmount.setScale(0, RoundingMode.HALF_UP)) != 0) {
            return ErrorCode.BAD_REQUEST;
        }
        return null;
    }

    private void confirmLockedBooking(Booking booking, UUID paymentId, BigDecimal transactionAmount,
                                      long pointsUsed, long pointsEarned) {
        booking.setPaymentStatus(PaymentStatus.PAID);
        booking.setBookingStatus(BookingStatus.CONFIRMED);
        booking.setConfirmedPaymentTransactionId(paymentId);
        booking.setTicketConfirmationFailure(null);
        booking.setLoyaltyPointsUsed(normalizePoints(pointsUsed));
        booking.setLoyaltyPointsEarned(normalizePoints(pointsEarned));
        bookingRepository.save(booking);

        if (paymentId != null || bookingEventsEnabled) {
            String email = booking.getCustomerInfo() == null ? null : booking.getCustomerInfo().getEmail();
            BookingConfirmedEvent event = new BookingConfirmedEvent(
                    UUID.randomUUID(), booking.getId(), paymentId, booking.getUserId(),
                    booking.getCinemaId(), booking.getShowtimeId(),
                    transactionAmount.setScale(0, RoundingMode.HALF_UP),
                    booking.getLoyaltyPointsUsed(), booking.getLoyaltyPointsEarned(), email, LocalDateTime.now(),
                    ticketCheckInService.issueForBooking(booking));
            bookingOutboxRepository.saveAndFlush(new BookingOutboxEntry(event, Instant.now()));
        }
    }

    private void replyWithConfirmationError(StreamObserver<ConfirmBookingPaymentReply> observer, ErrorCode error) {
        observer.onNext(ConfirmBookingPaymentReply.newBuilder()
                .setSuccess(false)
                .setErrorKey(error.name())
                .setMessage(error.getMessage())
                .build());
        observer.onCompleted();
    }

    @Override
    @Transactional
    public void upsertBookingPromotionSnapshot(UpsertBookingPromotionSnapshotRequest request,
                                               StreamObserver<UpsertBookingPromotionSnapshotReply> responseObserver) {
        UUID bookingId;
        try {
            bookingId = UUID.fromString(request.getBookingId());
        } catch (IllegalArgumentException ex) {
            responseObserver.onNext(buildPromotionSnapshotError(ErrorCode.INVALID_FORMAT));
            responseObserver.onCompleted();
            return;
        }

        try {
            Booking booking = bookingRepository.findLockedByIdAndIsDeletedFalse(bookingId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));

            BigDecimal grossAmount = normalizeAmount(booking.getFinalAmount());
            BigDecimal discountAmount = parseAmount(request.getPromotionDiscountAmount()).setScale(0, RoundingMode.HALF_UP);
            long loyaltyPointsUsed = normalizePoints(request.getLoyaltyPointsUsed());
            BigDecimal loyaltyPointsAmount = BigDecimal.valueOf(loyaltyPointsUsed);
            BigDecimal payableAmount = parseAmount(request.getPayableAmount()).setScale(0, RoundingMode.HALF_UP);

            if (discountAmount.compareTo(BigDecimal.ZERO) < 0
                    || payableAmount.compareTo(BigDecimal.ZERO) < 0
                    || grossAmount.subtract(discountAmount).subtract(loyaltyPointsAmount).setScale(0, RoundingMode.HALF_UP).compareTo(payableAmount) != 0) {
                log.warn(
                        "BOOKING_PROMOTION_SNAPSHOT_REJECTED reason=payable_amount_mismatch bookingId={} grossAmount={} discountAmount={} loyaltyPointsUsed={} payableAmount={}",
                        bookingId,
                        grossAmount,
                        discountAmount,
                        loyaltyPointsUsed,
                        payableAmount);
                throw new BusinessException(ErrorCode.BOOKING_PAYABLE_AMOUNT_MISMATCH);
            }

            booking.setPromotionId(parseNullableUuid(request.getPromotionId()));
            booking.setPromotionCode(blankToNull(request.getPromotionCode()));
            booking.setPromotionName(blankToNull(request.getPromotionName()));
            booking.setPromotionDiscountAmount(discountAmount);
            booking.setLoyaltyPointsUsed(loyaltyPointsUsed);
            booking.setLoyaltyPointsEarned(normalizePoints(request.getLoyaltyPointsEarned()));
            booking.setPayableAmount(payableAmount);
            bookingRepository.save(booking);

            responseObserver.onNext(UpsertBookingPromotionSnapshotReply.newBuilder()
                    .setSuccess(true)
                    .setMessage("Booking promotion snapshot updated successfully")
                    .setBooking(toPaymentContextPayload(booking))
                    .build());
            responseObserver.onCompleted();
        } catch (BusinessException ex) {
            responseObserver.onNext(UpsertBookingPromotionSnapshotReply.newBuilder()
                    .setSuccess(false)
                    .setErrorKey(ex.getErrorCode().name())
                    .setMessage(ex.getMessage())
                    .build());
            responseObserver.onCompleted();
        } catch (Exception ex) {
            log.error("Unexpected gRPC error while updating booking promotion snapshot", ex);
            responseObserver.onNext(UpsertBookingPromotionSnapshotReply.newBuilder()
                    .setSuccess(false)
                    .setErrorKey(ErrorCode.INTERNAL_ERROR.name())
                    .setMessage(ErrorCode.INTERNAL_ERROR.getMessage())
                    .build());
            responseObserver.onCompleted();
        }
    }

    @Override
    public void checkShowtimeBooked(
            CheckShowtimeBookedRequest request,
            StreamObserver<CheckShowtimeBookedReply> responseObserver) {
        UUID showtimeId;
        try {
            showtimeId = UUID.fromString(request.getShowtimeId());
        } catch (IllegalArgumentException ex) {
            responseObserver.onNext(CheckShowtimeBookedReply.newBuilder()
                    .setSuccess(false)
                    .setErrorKey(ErrorCode.INVALID_FORMAT.name())
                    .setMessage(ErrorCode.INVALID_FORMAT.getMessage())
                    .build());
            responseObserver.onCompleted();
            return;
        }

        try {
            boolean booked = bookingRepository.existsByShowtimeIdAndIsDeletedFalseAndBookingStatusIn(
                    showtimeId,
                    EnumSet.of(BookingStatus.PENDING, BookingStatus.RESERVED, BookingStatus.CONFIRMED));

            responseObserver.onNext(CheckShowtimeBookedReply.newBuilder()
                    .setSuccess(true)
                    .setMessage("Showtime booking status fetched successfully")
                    .setBooked(booked)
                    .build());
            responseObserver.onCompleted();
        } catch (BusinessException ex) {
            responseObserver.onNext(CheckShowtimeBookedReply.newBuilder()
                    .setSuccess(false)
                    .setErrorKey(ex.getErrorCode().name())
                    .setMessage(ex.getMessage())
                    .build());
            responseObserver.onCompleted();
        } catch (Exception ex) {
            log.error("Unexpected gRPC error while checking showtime booked status", ex);
            responseObserver.onNext(CheckShowtimeBookedReply.newBuilder()
                    .setSuccess(false)
                    .setErrorKey(ErrorCode.INTERNAL_ERROR.name())
                    .setMessage(ErrorCode.INTERNAL_ERROR.getMessage())
                    .build());
            responseObserver.onCompleted();
        }
    }

    @Override
    public void getSeatRuntimeStates(GetSeatRuntimeStatesRequest request,
                                     StreamObserver<GetSeatRuntimeStatesReply> responseObserver) {
        UUID showtimeId;
        try {
            showtimeId = UUID.fromString(request.getShowtimeId());
        } catch (IllegalArgumentException ex) {
            responseObserver.onNext(GetSeatRuntimeStatesReply.newBuilder()
                    .setSuccess(false)
                    .setErrorKey(ErrorCode.INVALID_FORMAT.name())
                    .setMessage(ErrorCode.INVALID_FORMAT.getMessage())
                    .build());
            responseObserver.onCompleted();
            return;
        }

        try {
            List<String> normalizedSeatCodes = request.getSeatCodesList().stream()
                    .map(code -> code == null ? "" : code.trim().toUpperCase(Locale.ROOT))
                    .filter(code -> !code.isBlank())
                    .toList();
            LocalDateTime now = LocalDateTime.now();

            Set<String> locked = bookingSeatItemRepository.findActiveLockedSeatCodesByShowtimeAndStatuses(
                            showtimeId,
                            normalizedSeatCodes,
                            EnumSet.of(BookingStatus.RESERVED, BookingStatus.PENDING),
                            now)
                    .stream()
                    .collect(Collectors.toSet());
            Set<String> booked = bookingSeatItemRepository.findSeatCodesByShowtimeAndStatuses(
                            showtimeId,
                            normalizedSeatCodes,
                            EnumSet.of(BookingStatus.CONFIRMED))
                    .stream()
                    .collect(Collectors.toSet());

            GetSeatRuntimeStatesReply.Builder builder = GetSeatRuntimeStatesReply.newBuilder()
                    .setSuccess(true)
                    .setMessage("Seat runtime states fetched successfully");

            for (String seatCode : normalizedSeatCodes) {
                String state = "AVAILABLE";
                if (locked.contains(seatCode)) {
                    state = "LOCKED";
                }
                if (booked.contains(seatCode)) {
                    state = "BOOKED";
                }
                builder.addSeatStates(SeatRuntimeStatePayload.newBuilder()
                        .setSeatCode(seatCode)
                        .setState(state)
                        .build());
            }

            responseObserver.onNext(builder.build());
            responseObserver.onCompleted();
        } catch (BusinessException ex) {
            responseObserver.onNext(GetSeatRuntimeStatesReply.newBuilder()
                    .setSuccess(false)
                    .setErrorKey(ex.getErrorCode().name())
                    .setMessage(ex.getMessage())
                    .build());
            responseObserver.onCompleted();
        } catch (Exception ex) {
            log.error("Unexpected gRPC error while fetching seat runtime states", ex);
            responseObserver.onNext(GetSeatRuntimeStatesReply.newBuilder()
                    .setSuccess(false)
                    .setErrorKey(ErrorCode.INTERNAL_ERROR.name())
                    .setMessage(ErrorCode.INTERNAL_ERROR.getMessage())
                    .build());
            responseObserver.onCompleted();
        }
    }

    @Override
    public void hasActiveBookingByShowtimeIds(HasActiveBookingByShowtimeIdsRequest request,
                                              StreamObserver<HasActiveBookingByShowtimeIdsReply> responseObserver) {
        try {
            Set<UUID> showtimeIds = request.getShowtimeIdsList().stream()
                    .map(raw -> {
                        try {
                            return UUID.fromString(raw);
                        } catch (IllegalArgumentException ex) {
                            throw new BusinessException(ErrorCode.INVALID_FORMAT);
                        }
                    })
                    .collect(Collectors.toSet());

            if (showtimeIds.isEmpty()) {
                responseObserver.onNext(HasActiveBookingByShowtimeIdsReply.newBuilder()
                        .setSuccess(true)
                        .setMessage("No showtime provided")
                        .setHasActiveBooking(false)
                        .build());
                responseObserver.onCompleted();
                return;
            }

            boolean hasActiveBooking = bookingRepository.existsByShowtimeIdInAndIsDeletedFalseAndBookingStatusIn(
                    showtimeIds,
                    EnumSet.of(BookingStatus.PENDING, BookingStatus.RESERVED, BookingStatus.CONFIRMED));

            responseObserver.onNext(HasActiveBookingByShowtimeIdsReply.newBuilder()
                    .setSuccess(true)
                    .setMessage("Active booking check completed")
                    .setHasActiveBooking(hasActiveBooking)
                    .build());
            responseObserver.onCompleted();
        } catch (BusinessException ex) {
            responseObserver.onNext(HasActiveBookingByShowtimeIdsReply.newBuilder()
                    .setSuccess(false)
                    .setErrorKey(ex.getErrorCode().name())
                    .setMessage(ex.getMessage())
                    .build());
            responseObserver.onCompleted();
        } catch (Exception ex) {
            log.error("Unexpected gRPC error while checking active bookings by showtime list", ex);
            responseObserver.onNext(HasActiveBookingByShowtimeIdsReply.newBuilder()
                    .setSuccess(false)
                    .setErrorKey(ErrorCode.INTERNAL_ERROR.name())
                    .setMessage(ErrorCode.INTERNAL_ERROR.getMessage())
                    .build());
            responseObserver.onCompleted();
        }
    }

    @Override
    public void checkUserEligibleForReview(
            CheckUserEligibleForReviewRequest request,
            StreamObserver<CheckUserEligibleForReviewReply> responseObserver) {
        UUID userId;
        UUID filmId;
        try {
            userId = UUID.fromString(request.getUserId());
            filmId = UUID.fromString(request.getFilmId());
        } catch (IllegalArgumentException ex) {
            responseObserver.onNext(CheckUserEligibleForReviewReply.newBuilder()
                    .setSuccess(false)
                    .setErrorKey(ErrorCode.INVALID_FORMAT.name())
                    .setMessage(ErrorCode.INVALID_FORMAT.getMessage())
                    .build());
            responseObserver.onCompleted();
            return;
        }

        try {
            List<Booking> bookings = bookingRepository.findAllByUserIdAndFilmIdAndIsDeletedFalseAndBookingStatusAndPaymentStatus(
                            userId,
                            filmId,
                            BookingStatus.CONFIRMED,
                            PaymentStatus.PAID)
                    .stream()
                    .toList();

            if (bookings.isEmpty()) {
                responseObserver.onNext(CheckUserEligibleForReviewReply.newBuilder()
                        .setSuccess(false)
                        .setErrorKey(ErrorCode.REVIEW_NOT_ELIGIBLE.name())
                        .setMessage(ErrorCode.REVIEW_NOT_ELIGIBLE.getMessage())
                        .build());
                responseObserver.onCompleted();
                return;
            }

            boolean eligible = bookings.stream()
                    .map(Booking::getShowtimeEndDateTime)
                    .filter(Objects::nonNull)
                    .anyMatch(endDateTime -> endDateTime.isBefore(LocalDateTime.now()));

            if (!eligible) {
                responseObserver.onNext(CheckUserEligibleForReviewReply.newBuilder()
                        .setSuccess(false)
                        .setErrorKey(ErrorCode.REVIEW_SHOWTIME_NOT_ENDED.name())
                        .setMessage(ErrorCode.REVIEW_SHOWTIME_NOT_ENDED.getMessage())
                        .build());
                responseObserver.onCompleted();
                return;
            }

            responseObserver.onNext(CheckUserEligibleForReviewReply.newBuilder()
                    .setSuccess(true)
                    .setMessage("Review eligibility checked successfully")
                    .setEligible(eligible)
                    .build());
            responseObserver.onCompleted();
        } catch (BusinessException ex) {
            responseObserver.onNext(CheckUserEligibleForReviewReply.newBuilder()
                    .setSuccess(false)
                    .setErrorKey(ex.getErrorCode().name())
                    .setMessage(ex.getMessage())
                    .build());
            responseObserver.onCompleted();
        } catch (Exception ex) {
            log.error("Unexpected gRPC error while checking review eligibility", ex);
            responseObserver.onNext(CheckUserEligibleForReviewReply.newBuilder()
                    .setSuccess(false)
                    .setErrorKey(ErrorCode.INTERNAL_ERROR.name())
                    .setMessage(ErrorCode.INTERNAL_ERROR.getMessage())
                    .build());
            responseObserver.onCompleted();
        }
    }

    private GetBookingPaymentContextReply buildPaymentContextError(ErrorCode errorCode) {
        return GetBookingPaymentContextReply.newBuilder()
                .setSuccess(false)
                .setErrorKey(errorCode.name())
                .setMessage(errorCode.getMessage())
                .build();
    }

    private UpsertBookingPromotionSnapshotReply buildPromotionSnapshotError(ErrorCode errorCode) {
        return UpsertBookingPromotionSnapshotReply.newBuilder()
                .setSuccess(false)
                .setErrorKey(errorCode.name())
                .setMessage(errorCode.getMessage())
                .build();
    }

    private BookingPaymentContextPayload toPaymentContextPayload(Booking booking) {
        return BookingPaymentContextPayload.newBuilder()
                .setBookingId(booking.getId() == null ? "" : booking.getId().toString())
                .setShowtimeId(booking.getShowtimeId() == null ? "" : booking.getShowtimeId().toString())
                .setCinemaId(booking.getCinemaId() == null ? "" : booking.getCinemaId().toString())
                .setFilmId(booking.getFilmId() == null ? "" : booking.getFilmId().toString())
                .setUserId(booking.getUserId() == null ? "" : booking.getUserId().toString())
                .setFinalAmount(booking.getFinalAmount() == null ? "0" : booking.getFinalAmount().toPlainString())
                .setReservedUntil(booking.getReservedUntil() == null ? "" : booking.getReservedUntil().toString())
                .setBookingStatus(booking.getBookingStatus() == null ? "" : booking.getBookingStatus().name())
                .setPaymentStatus(booking.getPaymentStatus() == null ? "" : booking.getPaymentStatus().name())
                .setTicketSubtotal(booking.getTicketSubtotal() == null ? "0" : booking.getTicketSubtotal().toPlainString())
                .setProductSubtotal(booking.getProductSubtotal() == null ? "0" : booking.getProductSubtotal().toPlainString())
                .setPromotionId(booking.getPromotionId() == null ? "" : booking.getPromotionId().toString())
                .setPromotionCode(booking.getPromotionCode() == null ? "" : booking.getPromotionCode())
                .setPromotionName(booking.getPromotionName() == null ? "" : booking.getPromotionName())
                .setPromotionDiscountAmount(booking.getPromotionDiscountAmount() == null ? "0" : booking.getPromotionDiscountAmount().toPlainString())
                .setPayableAmount(resolvePayableAmount(booking).toPlainString())
                .setLoyaltyPointsUsed(normalizePoints(booking.getLoyaltyPointsUsed()))
                .setLoyaltyPointsEarned(normalizePoints(booking.getLoyaltyPointsEarned()))
                .build();
    }

    private BigDecimal parseAmount(String rawAmount) {
        try {
            return rawAmount == null || rawAmount.isBlank() ? BigDecimal.ZERO : new BigDecimal(rawAmount);
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.INVALID_FORMAT);
        }
    }

    private BigDecimal normalizeAmount(BigDecimal amount) {
        return amount == null ? BigDecimal.ZERO : amount.setScale(0, RoundingMode.HALF_UP);
    }

    private long normalizePoints(Long points) {
        return points == null || points < 0 ? 0L : points;
    }

    private long normalizePoints(long points) {
        return Math.max(0L, points);
    }

    private BigDecimal resolvePayableAmount(Booking booking) {
        if (booking == null) {
            return BigDecimal.ZERO;
        }
        if (booking.getPayableAmount() != null) {
            return normalizeAmount(booking.getPayableAmount());
        }
        return normalizeAmount(booking.getFinalAmount()).subtract(normalizeAmount(booking.getPromotionDiscountAmount()));
    }

    private UUID parseNullableUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.INVALID_FORMAT);
        }
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private List<String> extractSeatCodes(List<com.cinema.booking_service.entity.BookingSeatItem> seatItems) {
        if (seatItems == null || seatItems.isEmpty()) {
            return List.of();
        }
        return seatItems.stream()
                .map(com.cinema.booking_service.entity.BookingSeatItem::getSeatCode)
                .map(code -> code == null ? "" : code.trim().toUpperCase(Locale.ROOT))
                .toList();
    }
}
