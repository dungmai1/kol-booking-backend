package kolbooking.datn.ai.dto;

import java.math.BigDecimal;
import java.util.List;

/**
 * Optional soft criteria block of POST /api/v1/ai-assistant/search. It never filters; it only
 * feeds scoring, tie-breaks and explanations, exactly like the planner's preferred criteria.
 */
public record AiSearchCriteria(
        String categorySlug,
        List<String> platforms,
        Long minFollowers,
        Long maxFollowers,
        BigDecimal minBudgetVnd,
        BigDecimal maxBudgetVnd,
        String city,
        String country,
        String gender,
        String serviceType
) implements AiSearchCriteriaInput {}
