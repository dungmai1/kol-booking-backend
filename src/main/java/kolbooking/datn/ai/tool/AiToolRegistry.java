package kolbooking.datn.ai.tool;

import kolbooking.datn.ai.dto.AiPlanning.ToolCall;
import kolbooking.datn.ai.service.AiCriteriaValidator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Typed allowlist of executable tools. A plan may only ask for a tool that is registered here;
 * anything else is a bad planner response, never a silent no-op.
 */
@Component
@RequiredArgsConstructor
public class AiToolRegistry {
    private final KolSearchTool kolSearch;

    public record Invocation(KolSearchTool.Args search) {}

    public Invocation validate(ToolCall call) {
        if (call == null || call.name() == null) throw AiCriteriaValidator.badResponse();
        if (!KolSearchTool.NAME.equals(call.name())) throw AiCriteriaValidator.badResponse();
        return new Invocation(kolSearch.parse(call.arguments()));
    }
}
