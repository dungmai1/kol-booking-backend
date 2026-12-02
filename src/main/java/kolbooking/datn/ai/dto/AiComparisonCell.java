package kolbooking.datn.ai.dto;

import java.math.BigDecimal;

/**
 * One metric cell of a comparison row. {@code value} is null when the fact is missing for this KOL
 * (then {@code reason} says why); {@code platform} is set for channel-derived metrics so callers
 * can see when two cells are not on the same platform.
 */
public record AiComparisonCell(Long kolId, BigDecimal value, String platform, String reason) {}
