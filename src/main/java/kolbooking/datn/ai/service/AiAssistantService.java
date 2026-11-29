package kolbooking.datn.ai.service;

import kolbooking.datn.ai.client.AiPlannerClient;
import kolbooking.datn.ai.dto.AiChatRequest;
import kolbooking.datn.ai.dto.AiChatResponse;
import kolbooking.datn.ai.dto.AiHealthResponse;
import kolbooking.datn.ai.dto.AiPlanning.*;
import kolbooking.datn.ai.dto.KolSearchCriteria;
import kolbooking.datn.common.exception.BusinessException;
import kolbooking.datn.common.repository.CategoryRepository;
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
    private final CategoryRepository categories;
    private final boolean structuredFallback;
    private final Semaphore slots;
    private final AiChatQuota quota = new AiChatQuota();
    private final ConcurrentHashMap.KeySetView<Long, Boolean> activeUsers = ConcurrentHashMap.newKeySet();

    public AiAssistantService(AiConversationService conversations, AiPlannerClient planner, AiCriteriaValidator validator,
            CategoryRepository categories, @Value("${app.ai-assistant.structured-fallback-enabled:false}") boolean structuredFallback,
            @Value("${app.ai-assistant.max-concurrent:8}") int maxConcurrent) {
        if (maxConcurrent < 1) throw new IllegalArgumentException("Assistant concurrency limit must be positive");
        this.conversations = conversations;
        this.planner = planner;
        this.validator = validator;
        this.categories = categories;
        this.structuredFallback = structuredFallback;
        this.slots = new Semaphore(maxConcurrent);
    }

    public AiChatResponse chat(AiChatRequest request) {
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
            Plan plan = planner.plan(new Request(2, UUID.randomUUID(), "vi-VN",
                    CONTACT.matcher(request.message()).replaceAll("[ẩn liên hệ]"), turn.state(), catalog));
            State updated = validator.apply(turn.state(), plan, catalog);
            Instant expires = conversations.complete(turn, updated);
            complete = true;
            List<String> questions = plan.intent() == Intent.OUT_OF_SCOPE ? List.of() : validator.questions(updated);
            String type = questions.isEmpty() ? plan.intent().name() : Intent.CLARIFY.name();
            String reply = !questions.isEmpty() ? "Mình cần làm rõ một vài tiêu chí."
                    : plan.intent() == Intent.OUT_OF_SCOPE ? "Mình có thể giúp bạn xác định tiêu chí tìm KOL."
                    : "Mình đã ghi nhận tiêu chí. Phiên bản này chưa truy vấn danh sách KOL.";
            return new AiChatResponse(turn.id().toString(), reply, type, toLegacy(updated), List.of(),
                    !questions.isEmpty(), questions, expires, version == 2 ? new Result(type, PublicState.from(updated), structuredFallback) : null);
        } finally {
            if (slotAcquired) slots.release();
            if (ownerAcquired) activeUsers.remove(owner);
            if (!complete) conversations.abandon(turn);
        }
    }

    public AiHealthResponse health() { return planner.health(); }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60_000)
    void purgeRateWindows() { quota.purge(); }

    private static BusinessException rateLimited() {
        return new BusinessException("AI đang bận. Vui lòng thử lại sau.", "AI_RATE_LIMITED", HttpStatus.TOO_MANY_REQUESTS);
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
