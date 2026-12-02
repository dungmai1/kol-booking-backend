package kolbooking.datn.ai.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Batch KOL comparison: identity columns (reusing the search match DTO), one row per comparable
 * metric, the field keys missing for at least one KOL, and the ranking scope when criteria were
 * provided (null means no score was attempted).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AiComparisonResponse(
        List<AiKolMatch> columns,
        List<AiComparisonRow> rows,
        List<String> missingFields,
        String rankingScope
) {}
