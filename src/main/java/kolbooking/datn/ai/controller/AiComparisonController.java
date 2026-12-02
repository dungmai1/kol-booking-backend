package kolbooking.datn.ai.controller;

import com.fasterxml.jackson.databind.JsonNode;
import kolbooking.datn.ai.dto.AiComparisonResponse;
import kolbooking.datn.ai.service.AiComparisonService;
import kolbooking.datn.common.dto.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/ai-assistant")
@RequiredArgsConstructor
public class AiComparisonController {

    private final AiComparisonService aiComparisonService;

    @PostMapping("/comparisons")
    @PreAuthorize("hasRole('BRAND')")
    public ApiResponse<AiComparisonResponse> compare(@RequestBody JsonNode request) {
        return ApiResponse.ok(aiComparisonService.compare(request));
    }
}
