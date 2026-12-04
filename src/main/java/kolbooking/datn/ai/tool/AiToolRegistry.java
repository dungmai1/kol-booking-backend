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
    private final KolComparisonTool kolComparison;

    public record Invocation(String name, KolSearchTool.Args search, KolComparisonTool.Args compare) {}

    public Invocation validate(ToolCall call) {
        if (call == null || call.name() == null) throw AiCriteriaValidator.badResponse("tool_missing_name");
        if (KolSearchTool.NAME.equals(call.name())) {
            return new Invocation(call.name(), kolSearch.parse(call.arguments()), null);
        }
        if (KolComparisonTool.NAME.equals(call.name())) {
            return new Invocation(call.name(), null, kolComparison.parse(call.arguments()));
        }
        throw AiCriteriaValidator.badResponse("tool_not_registered");
    }
}
