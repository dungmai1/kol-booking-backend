package kolbooking.datn.ai.dto;

import kolbooking.datn.ai.dto.AiPlanning.PublicCriteria;

import java.util.List;

/**
 * Structured search result: the effective criteria, the matched KOLs, whether more matches exist
 * beyond the limit, and the scope the ordering was produced in (Phase 2 has no ranker).
 */
public record AiSearchResponse(
        PublicCriteria criteria,
        List<AiKolMatch> matches,
        boolean hasMore,
        String rankingScope
) {}
