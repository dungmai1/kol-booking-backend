package kolbooking.datn.ai.service;

import kolbooking.datn.ai.client.AiPlannerClient;
import kolbooking.datn.ai.dto.AiChatRequest;
import kolbooking.datn.ai.dto.AiChatResponse;
import kolbooking.datn.ai.dto.AiHealthResponse;
import kolbooking.datn.ai.dto.AiKolMatch;
import kolbooking.datn.ai.dto.AiPlanning.*;
import kolbooking.datn.ai.dto.KolRecommendationItem;
import kolbooking.datn.ai.dto.KolSearchCriteria;
import kolbooking.datn.common.exception.BusinessException;
import kolbooking.datn.common.repository.CategoryRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import kolbooking.datn.common.util.SecurityUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;

@Service
public class AiAssistantService {
    private static final Pattern CONTACT = Pattern.compile(
            "(?iu)https?://\\S+|[\\p{L}0-9._%+-]+@[\\p{L}0-9.-]+\\.[\\p{L}]{2,}|(?<![\\p{L}\\d])(?:\\+84|0)(?:[ .-]?\\d){9}(?!\\d)");
    private final AiConversationService conversations;
    private final AiPlannerClient planner;
    private final AiCriteriaValidator validator;
    private final AiCriteriaResolver resolver;
    private final AiKolSearchService search;
    private final CategoryRepository categories;
    private final boolean structuredFallback;
    private final MeterRegistry metrics;
    private final Semaphore slots;
    private final AiChatQuota quota = new AiChatQuota();
    private final ConcurrentHashMap.KeySetView<Long, Boolean> activeUsers = ConcurrentHashMap.newKeySet();

    public AiAssistantService(AiConversationService conversations, AiPlannerClient planner, AiCriteriaValidator validator,
            AiCriteriaResolver resolver, AiKolSearchService search, CategoryRepository categories,
            @Value("${app.ai-assistant.structured-fallback-enabled:false}") boolean structuredFallback,
            @Value("${app.ai-assistant.max-concurrent:8}") int maxConcurrent,
            MeterRegistry metrics) {
        if (maxConcurrent < 1) throw new IllegalArgumentException("Assistant concurrency limit must be positive");
        this.conversations = conversations;
        this.planner = planner;
        this.validator = validator;
        this.resolver = resolver;
        this.search = search;
        this.categories = categories;
        this.structuredFallback = structuredFallback;
        this.metrics = metrics;
        this.slots = new Semaphore(maxConcurrent);
    }

    public AiChatResponse chat(AiChatRequest request) {
        Timer.Sample sample = Timer.start(metrics);
        String outcome = "ok";
        try {
            return chatOnce(request);
        } catch (RuntimeException failure) {
            outcome = "error";
            throw failure;
        } finally {
            sample.stop(Timer.builder("ai.chat.request").tag("outcome", outcome)
                    .publishPercentiles(0.5, 0.95).register(metrics));
        }
    }

    private AiChatResponse chatOnce(AiChatRequest request) {
        int version = request.schemaVersion() == null ? 1 : request.schemaVersion();
        if (version != 1 && version != 2) throw new BusinessException("Phiên bản yêu cầu không được hỗ trợ.",
                "VALIDATION_FAILED", HttpStatus.BAD_REQUEST);
        long owner = SecurityUtils.currentUserId();
        AiConversationService.Turn turn = conversations.begin(request.conversationId(), owner);
        boolean complete = false;
        boolean ownerAcquired = false;
        boolean slotAcquired = false;
        try {
            if (!quota.tryConsume(owner)) throw rateLimited();
            ownerAcquired = activeUsers.add(owner);
            if (!ownerAcquired || !(slotAcquired = slots.tryAcquire())) throw rateLimited();
            List<CategoryOption> catalog = categories.findAll(PageRequest.of(0, 500, Sort.by("slug"))).getContent().stream()
                    .map(category -> new CategoryOption(category.getSlug(), category.getName())).toList();
            Plan plan = plan(turn, request, catalog);
            boolean fellBack = plan == null;
            AiCriteriaValidator.Applied applied = plan == null ? null : validator.apply(turn.state(), plan, catalog);
            State updated = applied == null ? turn.state() : applied.state();
            Instant expires = conversations.complete(turn, updated);
            complete = true;

            boolean outOfScope = plan != null && plan.intent() == Intent.OUT_OF_SCOPE;
            List<String> questions = fellBack || outOfScope ? List.of() : validator.questions(updated);
            boolean searchable = questions.isEmpty() && !outOfScope
                    && (fellBack || applied.search() != null
                    || plan.intent() == Intent.SEARCH);
            int limit = applied != null && applied.search() != null
                    ? applied.search().limit() : AiKolSearchService.DEFAULT_LIMIT;
            AiKolSearchService.Result found = searchable
                    ? search.search(resolver.fromState(updated), limit)
                    : new AiKolSearchService.Result(List.of(), false, null);
            String type = !questions.isEmpty() ? Intent.CLARIFY.name()
                    : outOfScope ? Intent.OUT_OF_SCOPE.name()
                    : searchable ? Intent.SEARCH.name()
                    : plan.intent().name();
            String reply = reply(questions, outOfScope, searchable, fellBack, found.matches().size());
            List<KolRecommendationItem> recommendations = found.matches().stream()
                    .map(AiAssistantService::toLegacy).toList();
            return new AiChatResponse(turn.id().toString(), reply, type, toLegacy(updated), recommendations,
                    !questions.isEmpty(), questions, expires,
                    version == 2 ? new Result(type, PublicState.from(updated), structuredFallback,
                            found.matches(), found.hasMore(), found.rankingScope()) : null);
        } finally {
            if (slotAcquired) slots.release();
            if (ownerAcquired) activeUsers.remove(owner);
            if (!complete) conversations.abandon(turn);
        }
    }

    /**
     * Returns the parsed plan, or null when the planner is down and the saved criteria can still be
     * searched through the same engine (structured fallback). Outages only; a malformed response is
     * a contract failure and is never papered over.
     */
    private Plan plan(AiConversationService.Turn turn, AiChatRequest request, List<CategoryOption> catalog) {
        try {
            Plan plan = planner.plan(new Request(2, UUID.randomUUID(), "vi-VN",
                    CONTACT.matcher(request.message()).replaceAll("[ẩn liên hệ]"), turn.state(), catalog));
            return plan;
        } catch (BusinessException outage) {
            if (!structuredFallback || !isOutage(outage)) throw outage;
            if (resolver.fromState(turn.state()).isEmpty()) throw outage;
            return null;
        }
    }

    public AiHealthResponse health() { return planner.health(); }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60_000)
    void purgeRateWindows() { quota.purge(); }

    private static boolean isOutage(BusinessException ex) {
        return "AI_SERVICE_UNAVAILABLE".equals(ex.getErrorCode()) || "AI_SERVICE_TIMEOUT".equals(ex.getErrorCode());
    }

    private static String reply(List<String> questions, boolean outOfScope, boolean searchable,
                                boolean fellBack, int matches) {
        String prefix = fellBack ? "Trợ lý AI đang gián đoạn, kết quả theo tiêu chí đã lưu. " : "";
        if (!questions.isEmpty()) return prefix + "Mình cần làm rõ một vài tiêu chí.";
        if (outOfScope) return "Mình có thể giúp bạn xác định tiêu chí tìm KOL.";
        if (!searchable) return prefix + "Mình đã ghi nhận tiêu chí. Phiên bản này chưa truy vấn danh sách KOL.";
        if (matches == 0) return prefix + "Chưa có KOL nào khớp toàn bộ tiêu chí hiện tại.";
        return prefix + "Mình tìm thấy " + matches + " KOL phù hợp.";
    }

    private static BusinessException rateLimited() {
        return new BusinessException("AI đang bận. Vui lòng thử lại sau.", "AI_RATE_LIMITED", HttpStatus.TOO_MANY_REQUESTS);
    }

    /**
     * Legacy shape pinned by the frontend fixture: kolId, displayName and a numeric matchScore are
     * mandatory or the item is dropped. The score is the Phase 3 criteria-fit score (0-100); when
     * the ranker has no criteria to score it is 0 here (frontend renders it as unavailable) while
     * v2 keeps the honest null.
     */
    private static KolRecommendationItem toLegacy(AiKolMatch match) {
        Integer score = match.matchScore() == null ? 0 : match.matchScore();
        return new KolRecommendationItem(
                match.kolId(), match.slug(), match.displayName(), match.avatarUrl(), match.categories(),
                match.platforms(), legacyInt(match.priceFrom()), match.rating(),
                legacyInt(match.completedBookingCount()), score, match.reason(),
                match.explanation() == null ? List.of() : match.explanation().reasonCodes());
    }

    private static KolSearchCriteria toLegacy(State state) {
        Criteria r = state.required();
        Criteria p = state.preferred();
        String city = first(r.city(), p.city()), country = first(r.country(), p.country());
        String location = city == null ? country : country == null ? city : city + ", " + country;
        Criteria followers = r.minFollowers() != null || r.maxFollowers() != null ? r : p;
        Criteria budget = r.minBudgetVnd() != null || r.maxBudgetVnd() != null ? r : p;
        return new KolSearchCriteria(first(r.categorySlug(), p.categorySlug()), first(r.platforms(), p.platforms()),
                legacyInt(followers.minFollowers()), legacyInt(followers.maxFollowers()),
                legacyMoney(budget.minBudgetVnd()), legacyMoney(budget.maxBudgetVnd()),
                location, first(r.gender(), p.gender()), first(r.goal(), p.goal()), first(r.serviceType(), p.serviceType()));
    }

    private static <T> T first(T required, T preferred) { return required != null ? required : preferred; }
    private static Integer legacyInt(Long value) { return value == null || value > Integer.MAX_VALUE ? null : value.intValue(); }
    private static Integer legacyMoney(String value) {
        if (value == null) return null;
        try { return new BigDecimal(value).intValueExact(); }
        catch (ArithmeticException ignored) { return null; }
    }
}
