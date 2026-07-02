package kolbooking.datn.booking.service;

import jakarta.transaction.Transactional;
import kolbooking.datn.auth.domain.Role;
import kolbooking.datn.booking.domain.Booking;
import kolbooking.datn.booking.domain.BookingDeliverable;
import kolbooking.datn.booking.domain.BookingMessage;
import kolbooking.datn.booking.domain.BookingStatus;
import kolbooking.datn.booking.domain.BookingStatusHistory;
import kolbooking.datn.booking.domain.DeliverableStatus;
import kolbooking.datn.booking.dto.BookingMessageRequest;
import kolbooking.datn.booking.dto.BookingMessageResponse;
import kolbooking.datn.booking.dto.BookingResponse;
import kolbooking.datn.booking.dto.CreateBookingRequest;
import kolbooking.datn.booking.dto.ReasonRequest;
import kolbooking.datn.booking.dto.RequestRevisionRequest;
import kolbooking.datn.booking.dto.SubmitDeliverableRequest;
import kolbooking.datn.booking.event.BookingMessageSentEvent;
import kolbooking.datn.booking.event.BookingStatusChangedEvent;
import kolbooking.datn.booking.repository.BookingDeliverableRepository;
import kolbooking.datn.booking.repository.BookingMessageRepository;
import kolbooking.datn.booking.repository.BookingRepository;
import kolbooking.datn.booking.repository.BookingStatusHistoryRepository;
import kolbooking.datn.brand.domain.BrandProfile;
import kolbooking.datn.brand.service.BrandProfileService;
import kolbooking.datn.common.dto.PageResponse;
import kolbooking.datn.common.exception.BusinessException;
import kolbooking.datn.common.exception.ErrorCode;
import kolbooking.datn.common.exception.ResourceNotFoundException;
import kolbooking.datn.common.util.SecurityUtils;
import kolbooking.datn.kol.domain.KolProfile;
import kolbooking.datn.kol.service.KolProfileService;
import kolbooking.datn.payment.domain.PaymentOrder;
import kolbooking.datn.payment.domain.PaymentOrderStatus;
import kolbooking.datn.payment.repository.PaymentOrderRepository;
import kolbooking.datn.payment.service.WalletService;
import kolbooking.datn.product.repository.ProductApplicationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

@Slf4j
@Service
@RequiredArgsConstructor
public class BookingService {

    private final BookingRepository bookingRepository;
    private final BookingStatusHistoryRepository historyRepository;
    private final BookingMessageRepository messageRepository;
    private final BookingDeliverableRepository deliverableRepository;
    private final KolProfileService kolProfileService;
    private final BrandProfileService brandProfileService;
    private final WalletService walletService;
    private final PaymentOrderRepository paymentOrderRepository;
    private final ProductApplicationRepository applicationRepository;
    private final ApplicationEventPublisher eventPublisher;

    @Lazy
    @Autowired
    private BookingChatSseRegistry chatSseRegistry;

    @Value("${app.platform.fee-percent:10}")
    private BigDecimal platformFeePercent;

    @Transactional
    public BookingResponse createBooking(CreateBookingRequest req) {
        if (SecurityUtils.currentRole() != Role.BRAND) {
            throw new BusinessException("Only BRAND can create bookings",
                    ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN);
        }
        BrandProfile brand = brandProfileService.getCurrentBrandProfile();
        KolProfile kol = kolProfileService.requireApprovedById(req.kolProfileId());

        if (!req.endDate().isAfter(req.startDate())) {
            throw new BusinessException("Ngày kết thúc phải sau ngày bắt đầu",
                    ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST);
        }

        Booking b = Booking.builder()
                .brandProfileId(brand.getId())
                .brandCompanyName(brand.getCompanyName())
                .kolProfileId(kol.getId())
                .kolDisplayName(kol.getDisplayName())
                .campaignTitle(req.campaignTitle())
                .campaignBrief(req.campaignBrief())
                .deliverables(req.deliverables())
                .attachmentUrl(blankToNull(req.attachmentUrl()))
                .budget(req.budget())
                .platformFeePercent(platformFeePercent)
                .startDate(req.startDate())
                .endDate(req.endDate())
                .status(BookingStatus.PENDING)
                .build();
        b = bookingRepository.save(b);

        recordHistory(b.getId(), null, BookingStatus.PENDING, SecurityUtils.currentUserId(), null);
        eventPublisher.publishEvent(new BookingStatusChangedEvent(
                b.getId(), null, BookingStatus.PENDING, SecurityUtils.currentUserId()));
        log.info("Booking created: bookingId={}, brand={}, kol={}, budget={}",
                b.getId(), brand.getId(), kol.getId(), b.getBudget());
        return BookingMapper.toDto(b);
    }

    /**
     * Creates a PENDING booking from an accepted product application. The acting brand owns
     * {@code brandProfileId}; ownership/role is validated by the caller. Returns the persisted
     * entity so the caller can link it back to the application.
     */
    @Transactional
    public Booking createBookingFromApplication(Long brandProfileId, String brandCompanyName,
                                                Long kolProfileId, String kolDisplayName,
                                                String campaignTitle, String campaignBrief,
                                                String deliverables, String attachmentUrl, BigDecimal budget,
                                                LocalDate startDate, LocalDate endDate) {
        Booking b = Booking.builder()
                .brandProfileId(brandProfileId)
                .brandCompanyName(brandCompanyName)
                .kolProfileId(kolProfileId)
                .kolDisplayName(kolDisplayName)
                .campaignTitle(campaignTitle)
                .campaignBrief(campaignBrief)
                .deliverables(deliverables)
                .attachmentUrl(blankToNull(attachmentUrl))
                .budget(budget)
                .platformFeePercent(platformFeePercent)
                .startDate(startDate)
                .endDate(endDate)
                .status(BookingStatus.PENDING)
                .build();
        b = bookingRepository.save(b);

        Long actor = SecurityUtils.currentUserIdSafe();
        recordHistory(b.getId(), null, BookingStatus.PENDING, actor, "Created from product application");
        eventPublisher.publishEvent(new BookingStatusChangedEvent(b.getId(), null, BookingStatus.PENDING, actor));
        log.info("Booking created from application: bookingId={}, brand={}, kol={}, budget={}",
                b.getId(), brandProfileId, kolProfileId, budget);
        return b;
    }

    /** Persists the settlement breakdown computed at completion onto the booking. */
    @Transactional
    public void recordSettlement(Booking booking, BigDecimal feeAmount, BigDecimal netAmount) {
        booking.setPlatformFeeAmount(feeAmount);
        booking.setKolNetAmount(netAmount);
        bookingRepository.save(booking);
    }

    @Transactional
    public BookingResponse acceptByKol(Long bookingId) {
        Booking b = requireBookingFor(bookingId, Role.KOL);
        Booking updated = transition(b, BookingStatus.ACCEPTED, null);
        return BookingMapper.toDto(updated);
    }

    @Transactional
    public BookingResponse rejectByKol(Long bookingId, ReasonRequest req) {
        Booking b = requireBookingFor(bookingId, Role.KOL);
        String reason = req == null ? null : req.reason();
        Booking updated = transition(b, BookingStatus.REJECTED, reason);
        updated.setRejectReason(reason);
        bookingRepository.save(updated);
        return BookingMapper.toDto(updated);
    }

    @Transactional
    public BookingResponse cancelByBrand(Long bookingId, ReasonRequest req) {
        Booking b = requireBookingFor(bookingId, Role.BRAND);
        if (b.getStatus() != BookingStatus.PENDING && b.getStatus() != BookingStatus.ACCEPTED) {
            throw new BusinessException("Only PENDING or unpaid ACCEPTED bookings can be cancelled by Brand",
                    ErrorCode.BUSINESS_ERROR, HttpStatus.CONFLICT);
        }
        PaymentOrder latestOrder = paymentOrderRepository.findFirstByBookingIdOrderByCreatedAtDesc(bookingId)
                .orElse(null);
        if (latestOrder != null && latestOrder.getStatus() == PaymentOrderStatus.PAID) {
            throw new BusinessException("Booking đã được thanh toán, không thể hủy bằng luồng Brand thông thường",
                    ErrorCode.BUSINESS_ERROR, HttpStatus.CONFLICT);
        }
        String reason = req == null ? null : req.reason();
        Booking updated = transition(b, BookingStatus.CANCELLED, reason);
        updated.setCancelReason(reason);
        bookingRepository.save(updated);
        cancelPendingPaymentOrder(latestOrder);
        return BookingMapper.toDto(updated);
    }

    @Transactional
    public BookingResponse markInProgress(Long bookingId) {
        Booking b = bookingRepository.findById(bookingId)
                .orElseThrow(() -> ResourceNotFoundException.of("Booking", bookingId));
        Booking updated = transition(b, BookingStatus.IN_PROGRESS, "Payment received");
        return BookingMapper.toDto(updated);
    }

    @Transactional
    public BookingResponse submitDeliverable(Long bookingId, SubmitDeliverableRequest req) {
        Booking b = requireBookingFor(bookingId, Role.KOL);
        if (b.getStatus() != BookingStatus.IN_PROGRESS) {
            throw new BusinessException("Booking must be IN_PROGRESS to submit deliverable",
                    ErrorCode.BUSINESS_ERROR, HttpStatus.CONFLICT);
        }
        BookingDeliverable d = BookingDeliverable.builder()
                .bookingId(b.getId())
                .type(req.type())
                .platform(req.platform())
                .submittedUrl(req.submittedUrl())
                .note(req.note())
                .submittedAt(Instant.now())
                .status(DeliverableStatus.SUBMITTED)
                .build();
        deliverableRepository.save(d);

        b.setRevisionFeedback(null);
        b.setRevisionRequestedAt(null);
        bookingRepository.save(b);

        Booking updated = transition(b, BookingStatus.DELIVERED, "Deliverable submitted");
        return BookingMapper.toDto(updated, deliverableRepository.findByBookingId(updated.getId()));
    }

    @Transactional
    public BookingResponse approveDelivery(Long bookingId) {
        Booking b = requireBookingFor(bookingId, Role.BRAND);
        if (b.getStatus() != BookingStatus.DELIVERED) {
            throw new BusinessException("Only DELIVERED bookings can be approved",
                    ErrorCode.BUSINESS_ERROR, HttpStatus.CONFLICT);
        }
        Booking updated = transition(b, BookingStatus.COMPLETED, "Brand approved delivery");
        return BookingMapper.toDto(updated);
    }

    /**
     * Brand rejects the submitted deliverable. Full escrow is refunded to the Brand wallet;
     * KOL receives nothing. Distinct from dispute (admin-mediated).
     */
    @Transactional
    public BookingResponse rejectDelivery(Long bookingId, ReasonRequest req) {
        Booking b = requireBookingFor(bookingId, Role.BRAND);
        if (b.getStatus() != BookingStatus.DELIVERED) {
            throw new BusinessException("Only DELIVERED bookings can reject delivery",
                    ErrorCode.BUSINESS_ERROR, HttpStatus.CONFLICT);
        }
        BrandProfile brand = brandProfileService.getByUserId(SecurityUtils.currentUserId());
        String reason = req == null ? null : req.reason();
        walletService.refundBrand(brand.getUserId(), b.getBudget(), b.getId(),
                "Delivery rejected by Brand" + (reason == null || reason.isBlank() ? "" : ": " + reason));
        b.setCancelReason(reason);
        transition(b, BookingStatus.DELIVERY_REJECTED, reason);
        log.info("Delivery rejected: bookingId={}, brand={}, refund={}", b.getId(), brand.getId(), b.getBudget());
        return BookingMapper.toDto(b);
    }

    /**
     * Brand requests KOL to revise submitted content. Booking returns to IN_PROGRESS;
     * escrow is not refunded. Latest SUBMITTED deliverable is marked REJECTED with feedback.
     */
    @Transactional
    public BookingResponse requestRevision(Long bookingId, RequestRevisionRequest req) {
        Booking b = requireBookingFor(bookingId, Role.BRAND);
        if (b.getStatus() != BookingStatus.DELIVERED) {
            throw new BusinessException("Only DELIVERED bookings can request revision",
                    ErrorCode.BUSINESS_ERROR, HttpStatus.CONFLICT);
        }
        String reason = req.reason().trim();

        deliverableRepository
                .findTopByBookingIdAndStatusOrderBySubmittedAtDesc(b.getId(), DeliverableStatus.SUBMITTED)
                .ifPresent(d -> {
                    d.setStatus(DeliverableStatus.REJECTED);
                    d.setBrandFeedback(reason);
                    deliverableRepository.save(d);
                });

        b.setRevisionFeedback(reason);
        b.setRevisionRequestedAt(Instant.now());
        bookingRepository.save(b);

        Booking updated = transition(b, BookingStatus.IN_PROGRESS, "Brand requested revision");
        log.info("Revision requested: bookingId={}, brandProfileId={}", updated.getId(), updated.getBrandProfileId());
        return BookingMapper.toDto(updated, deliverableRepository.findByBookingId(updated.getId()));
    }

    @Transactional
    public BookingResponse dispute(Long bookingId, ReasonRequest req) {
        Booking b = requireBookingFor(bookingId, Role.BRAND);
        if (b.getStatus() != BookingStatus.DELIVERED) {
            throw new BusinessException("Only DELIVERED bookings can be disputed",
                    ErrorCode.BUSINESS_ERROR, HttpStatus.CONFLICT);
        }
        Booking updated = transition(b, BookingStatus.DISPUTED, req == null ? null : req.reason());
        return BookingMapper.toDto(updated);
    }

    @Transactional
    public BookingResponse adminCancel(Long bookingId, ReasonRequest req) {
        Booking b = bookingRepository.findById(bookingId)
                .orElseThrow(() -> ResourceNotFoundException.of("Booking", bookingId));
        String reason = req == null ? null : req.reason();
        Booking updated = transition(b, BookingStatus.CANCELLED_BY_ADMIN, reason);
        updated.setCancelReason(reason);
        bookingRepository.save(updated);
        return BookingMapper.toDto(updated);
    }

    public BookingResponse getBookingForParticipant(Long bookingId) {
        Booking b = requireBookingForEither(bookingId);
        String kolApplicationDocumentUrl = applicationRepository.findByBookingId(b.getId())
                .map(a -> extractApplicationDocumentUrl(a.getMessage()))
                .orElse(null);
        return BookingMapper.toDto(b, deliverableRepository.findByBookingId(b.getId()),
                kolApplicationDocumentUrl);
    }

    /**
     * Pulls the document URL out of a KOL's application message. The frontend embeds it as a
     * leading {@code "Tài liệu đính kèm: <url>"} line (see {@code lib/products/application-documents.ts}
     * and {@code lib/applications/message.ts}); everything else is the KOL's free-text pitch.
     * Returns {@code null} for legacy applications that predate the attachment feature.
     */
    private static final String APPLICATION_DOCUMENT_PREFIX = "Tài liệu đính kèm:";

    static String extractApplicationDocumentUrl(String message) {
        if (message == null || message.isBlank()) return null;
        for (String line : message.split("\n")) {
            String trimmed = line.strip();
            if (trimmed.startsWith(APPLICATION_DOCUMENT_PREFIX)) {
                String url = trimmed.substring(APPLICATION_DOCUMENT_PREFIX.length()).strip();
                if (!url.isEmpty()) return url;
            }
        }
        return null;
    }

    public Booking getBookingEntity(Long bookingId) {
        return bookingRepository.findById(bookingId)
                .orElseThrow(() -> ResourceNotFoundException.of("Booking", bookingId));
    }

    public PageResponse<BookingResponse> listMineForBrand(int page, int size) {
        if (size <= 0 || size > 100) size = 20;
        if (page < 0) page = 0;
        BrandProfile brand = brandProfileService.getCurrentBrandProfile();
        Page<Booking> result = bookingRepository.findByBrandProfileId(
                brand.getId(), PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt")));
        return PageResponse.of(result.map(BookingMapper::toDto));
    }

    public PageResponse<BookingResponse> listIncomingForKol(int page, int size) {
        if (size <= 0 || size > 100) size = 20;
        if (page < 0) page = 0;
        KolProfile kol = kolProfileService.getByUserId(SecurityUtils.currentUserId());
        Page<Booking> result = bookingRepository.findByKolProfileId(
                kol.getId(), PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt")));
        return PageResponse.of(result.map(BookingMapper::toDto));
    }

    @Transactional
    public BookingMessageResponse sendMessage(Long bookingId, BookingMessageRequest req) {
        Booking b = requireBookingForEither(bookingId);
        String trimmedContent = req.content().trim();
        if (trimmedContent.isEmpty()) {
            throw new BusinessException("Nội dung tin nhắn không được để trống",
                    ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST);
        }
        BookingMessage m = BookingMessage.builder()
                .bookingId(b.getId())
                .senderUserId(SecurityUtils.currentUserId())
                .content(trimmedContent)
                .attachmentUrl(req.attachmentUrl())
                .build();
        m = messageRepository.save(m);
        eventPublisher.publishEvent(new BookingMessageSentEvent(b.getId(), m.getSenderUserId()));
        BookingMessageResponse response = BookingMapper.toDto(m);
        // Push SSE after commit so recipients see committed data when they re-fetch
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                chatSseRegistry.push(bookingId, response);
            }
        });
        return response;
    }

    public PageResponse<BookingMessageResponse> listMessages(Long bookingId, int page, int size) {
        requireBookingForEither(bookingId);
        if (size <= 0 || size > 200) size = 50;
        if (page < 0) page = 0;
        Page<BookingMessage> result = messageRepository.findByBookingIdOrderByCreatedAtDesc(
                bookingId, PageRequest.of(page, size));
        return PageResponse.of(result.map(BookingMapper::toDto));
    }

    /**
     * Transitions a booking to the target status with a pessimistic write lock to prevent
     * concurrent double-disbursement (EC-1, EC-2). Returns the freshly locked Booking so
     * callers can set additional fields (reject reason, cancel reason) and those writes land
     * on the same entity that is actually persisted.
     */
    @Transactional
    public Booking transition(Booking b, BookingStatus target, String note) {
        Booking locked = bookingRepository.findByIdForUpdate(b.getId())
                .orElseThrow(() -> ResourceNotFoundException.of("Booking", b.getId()));
        BookingStatus prev = locked.getStatus();
        BookingStateMachine.ensureTransition(prev, target);
        locked.setStatus(target);
        bookingRepository.save(locked);
        recordHistory(locked.getId(), prev, target, SecurityUtils.currentUserIdSafe(), note);
        eventPublisher.publishEvent(new BookingStatusChangedEvent(
                locked.getId(), prev, target, SecurityUtils.currentUserIdSafe()));
        log.info("Booking {} transitioned {} -> {}", locked.getId(), prev, target);
        return locked;
    }

    private void recordHistory(Long bookingId, BookingStatus from, BookingStatus to, Long userId, String note) {
        historyRepository.save(BookingStatusHistory.builder()
                .bookingId(bookingId)
                .fromStatus(from)
                .toStatus(to)
                .changedByUser(userId)
                .note(note)
                .build());
    }

    private void cancelPendingPaymentOrder(PaymentOrder order) {
        if (order == null || order.getStatus() != PaymentOrderStatus.PENDING) {
            return;
        }
        order.setStatus(PaymentOrderStatus.CANCELLED);
        paymentOrderRepository.save(order);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private Booking requireBookingFor(Long bookingId, Role role) {
        Booking b = bookingRepository.findById(bookingId)
                .orElseThrow(() -> ResourceNotFoundException.of("Booking", bookingId));
        Long userId = SecurityUtils.currentUserId();
        if (role == Role.BRAND) {
            BrandProfile brand = brandProfileService.getByUserId(userId);
            if (!brand.getId().equals(b.getBrandProfileId())) {
                throw new BusinessException("Not your booking", ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN);
            }
        } else if (role == Role.KOL) {
            KolProfile kol = kolProfileService.getByUserId(userId);
            if (!kol.getId().equals(b.getKolProfileId())) {
                throw new BusinessException("Not your booking", ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN);
            }
        }
        return b;
    }

    private Booking requireBookingForEither(Long bookingId) {
        Booking b = bookingRepository.findById(bookingId)
                .orElseThrow(() -> ResourceNotFoundException.of("Booking", bookingId));
        Long userId = SecurityUtils.currentUserId();
        Role role = SecurityUtils.currentRole();
        if (role == Role.ADMIN) return b;
        if (role == Role.BRAND) {
            BrandProfile brand = brandProfileService.getByUserId(userId);
            if (brand.getId().equals(b.getBrandProfileId())) return b;
        } else if (role == Role.KOL) {
            KolProfile kol = kolProfileService.getByUserId(userId);
            if (kol.getId().equals(b.getKolProfileId())) return b;
        }
        throw new BusinessException("Not your booking", ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN);
    }
}
