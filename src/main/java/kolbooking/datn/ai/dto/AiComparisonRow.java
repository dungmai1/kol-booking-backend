package kolbooking.datn.ai.dto;

import java.util.List;

/**
 * One comparable metric. {@code comparable} is false when the cells cannot be fairly compared
 * (missing data, or channel metrics across different platforms); in that case {@code bestKolId} is
 * null and {@code note} explains why. {@code bestKolId} is also null on a genuine tie.
 */
public record AiComparisonRow(
        String key,
        String label,
        String unit,
        boolean comparable,
        Long bestKolId,
        String note,
        List<AiComparisonCell> cells
) {}
