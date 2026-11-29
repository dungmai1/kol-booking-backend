package kolbooking.datn.ai.dto;

import java.util.List;

/**
 * Deterministic explanation of a match score. The reason string is rendered in Java from reason
 * codes plus the matched evidence rows and the score version; no model text ends up here.
 */
public record RecommendationExplanation(
        String scoreVersion,
        Integer score,
        Double coverage,
        boolean tied,
        List<String> reasonCodes,
        List<String> missingSignals,
        String reason
) {}
