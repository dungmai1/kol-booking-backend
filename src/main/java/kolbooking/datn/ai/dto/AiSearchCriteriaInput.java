package kolbooking.datn.ai.dto;

import java.math.BigDecimal;
import java.util.List;

/** Canonical criteria fields accepted by the structured search form. */
public interface AiSearchCriteriaInput {
    String categorySlug();
    List<String> platforms();
    Long minFollowers();
    Long maxFollowers();
    BigDecimal minBudgetVnd();
    BigDecimal maxBudgetVnd();
    String city();
    String country();
    String gender();
    String serviceType();
}
