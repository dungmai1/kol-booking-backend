package kolbooking.datn.ai.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import kolbooking.datn.ai.dto.AiPlanning.State;
import kolbooking.datn.ai.repository.AiConversationRepository;
import kolbooking.datn.ai.repository.AiConversationRepository.Row;
import kolbooking.datn.common.exception.BusinessException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

@Service
public class AiConversationService {
    private static final Duration IDLE = Duration.ofHours(24);
    private static final Duration HARD = Duration.ofDays(7);
    private static final Duration TOMBSTONE = Duration.ofHours(24);
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final int CAP = 10;
    private final AiConversationRepository repository;
    private final ObjectMapper json;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public AiConversationService(AiConversationRepository repository, ObjectMapper json) {
        this(repository, json, Clock.systemUTC());
    }

    AiConversationService(AiConversationRepository repository, ObjectMapper json, Clock clock) {
        this.repository = repository;
        this.json = json;
        this.clock = clock;
    }

    public record Turn(UUID id, UUID leaseId, long brandId, long userId, long revision, State state, boolean fresh) {}

    @Transactional
    public Turn begin(String conversationId, long userId) {
        long brandId = approvedBrand(userId);
        UUID lease = UUID.randomUUID();
        if (conversationId == null) {
            // Reserve no storage until planning succeeds; outages must not evict working conversations.
            return new Turn(UUID.randomUUID(), lease, brandId, userId, 0, State.empty(), true);
        }
        UUID id = parseId(conversationId);
        Row row = owned(id, brandId, userId);
        Instant now = clock.instant();
        requireLive(row, now);
        if (row.leaseUntil() != null && row.leaseUntil().isAfter(now)) throw busy();
        State state = deserialize(row.state());
        repository.reserve(id, lease, now.plus(LEASE));
        return new Turn(id, lease, brandId, userId, row.revision(), state, false);
    }

    @Transactional
    public Instant complete(Turn turn, State state) {
        if (approvedBrand(turn.userId()) != turn.brandId()) throw missing();
        String payload = serialize(state);
        if (turn.fresh()) {
            Instant now = clock.instant();
            if (repository.countActive(turn.brandId(), now) >= CAP && !repository.evictLeastRecent(turn.brandId(), now)) {
                throw new BusinessException("Quá nhiều phiên đang xử lý. Vui lòng thử lại.",
                        "CONVERSATION_CAPACITY_BUSY", HttpStatus.CONFLICT);
            }
            Instant expires = now.plus(IDLE);
            repository.insert(turn.id(), turn.brandId(), turn.userId(), payload, now, expires);
            return expires;
        }
        Row row = owned(turn.id(), turn.brandId(), turn.userId());
        Instant now = clock.instant();
        requireLive(row, now);
        Instant hard = row.createdAt().plus(HARD);
        Instant idle = now.plus(IDLE);
        Instant expires = idle.isBefore(hard) ? idle : hard;
        if (!repository.commit(turn.id(), turn.leaseId(), turn.revision(), payload, now, expires)) throw busy();
        return expires;
    }

    @Transactional
    public void abandon(Turn turn) {
        if (!turn.fresh()) repository.release(turn.id(), turn.leaseId());
    }

    @Scheduled(fixedDelayString = "${app.ai-assistant.purge-interval-ms:300000}")
    @Transactional
    public void purge() {
        Instant now = clock.instant();
        repository.purge(now, now.minus(TOMBSTONE));
    }

    private long approvedBrand(long userId) {
        return repository.lockApprovedBrand(userId).orElseThrow(() -> new BusinessException(
                "Hồ sơ brand chưa được duyệt.", "BRAND_PROFILE_NOT_APPROVED", HttpStatus.FORBIDDEN));
    }

    private Row owned(UUID id, long brandId, long userId) {
        return repository.lockOwned(id, brandId, userId).orElseThrow(AiConversationService::missing);
    }

    private static void requireLive(Row row, Instant now) {
        if (row.terminatedAt() != null) {
            if (!row.terminatedAt().plus(TOMBSTONE).isAfter(now)) throw missing();
            if ("EVICTED".equals(row.terminationReason())) throw new BusinessException(
                    "Phiên đã đóng. Hãy bắt đầu phiên mới.", "CONVERSATION_EVICTED", HttpStatus.NOT_FOUND);
            throw expired();
        }
        if (!row.expiresAt().isAfter(now)) {
            if (!row.expiresAt().plus(TOMBSTONE).isAfter(now)) throw missing();
            throw expired();
        }
    }

    private static UUID parseId(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) return id;
        } catch (IllegalArgumentException ignored) { }
        throw missing();
    }

    private static BusinessException expired() {
        return new BusinessException("Phiên đã hết hạn. Hãy bắt đầu phiên mới.",
                "CONVERSATION_EXPIRED", HttpStatus.NOT_FOUND);
    }

    private static BusinessException missing() {
        return new BusinessException("Không tìm thấy phiên.", "CONVERSATION_NOT_FOUND", HttpStatus.NOT_FOUND);
    }

    private static BusinessException busy() {
        return new BusinessException("Phiên đang xử lý hoặc lượt đã hết hạn. Vui lòng thử lại.",
                "CONVERSATION_BUSY", HttpStatus.CONFLICT);
    }

    private String serialize(State state) {
        try { return json.writeValueAsString(state); }
        catch (JsonProcessingException e) { throw new IllegalStateException("Cannot encode assistant state"); }
    }

    private State deserialize(String state) {
        try { return json.readValue(state, State.class); }
        catch (JsonProcessingException e) { throw new IllegalStateException("Cannot decode assistant state"); }
    }
}
