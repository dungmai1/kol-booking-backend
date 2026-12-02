package kolbooking.datn.ai.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

public record AiChatResponse(
        String conversationId,
        String reply,
        String intent,
        KolSearchCriteria criteria,
        List<KolRecommendationItem> recommendations,
        boolean needClarification,
        List<String> clarificationQuestions,
        @JsonFormat(shape = JsonFormat.Shape.STRING) Instant expiresAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) AiPlanning.Result result,
        @JsonInclude(JsonInclude.Include.NON_NULL) AiComparisonResponse comparison
) {}
