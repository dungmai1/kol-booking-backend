package kolbooking.datn.ai.dto;

import java.math.BigDecimal;
import java.util.List;

/**
 * Canonical body of POST /api/v1/ai-assistant/search. Only these fields are accepted; the
 * controller rejects any other key (including inside {@code preferred}) before conversion.
 * Every top-level criteria field is a hard filter; {@code preferred} is optional and soft.
 */
public record AiSearchRequest(
        String categorySlug,
        List<String> platforms,
        Long minFollowers,
        Long maxFollowers,
        BigDecimal minBudgetVnd,
        BigDecimal maxBudgetVnd,
        String city,
        String country,
        String gender,
        String serviceType,
        String goal,
        Integer limit,
        AiSearchCriteria preferred
) implements AiSearchCriteriaInput {}
