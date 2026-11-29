package kolbooking.datn.kol.dto;

/**
 * A search ask split the way the planner states it: required criteria are hard filters, preferred
 * criteria are soft and only feed scoring, tie-breaks and explanations. The goal is campaign
 * context, never a filter.
 */
public record KolAiQuery(KolAiCriteria required, KolAiCriteria preferred, String goal) {
    public KolAiQuery {
        required = required == null ? KolAiCriteria.empty() : required;
        preferred = preferred == null ? KolAiCriteria.empty() : preferred;
    }

    public static KolAiQuery of(KolAiCriteria required) {
        return new KolAiQuery(required, null, null);
    }

    public boolean isEmpty() {
        return required.isEmpty() && preferred.isEmpty();
    }
}
