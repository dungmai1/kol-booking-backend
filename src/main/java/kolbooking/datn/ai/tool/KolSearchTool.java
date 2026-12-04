package kolbooking.datn.ai.tool;

import com.fasterxml.jackson.databind.JsonNode;
import kolbooking.datn.ai.service.AiCriteriaValidator;
import kolbooking.datn.ai.service.AiKolSearchService;
import org.springframework.stereotype.Component;

import java.util.Iterator;

/**
 * The only tool the Phase 2 dispatcher can execute. Arguments are an allowlist: only
 * {@code limit} is accepted, and criteria always come from Spring-validated conversation state,
 * never from the model's tool arguments.
 */
@Component
public class KolSearchTool {
    public static final String NAME = "search_kols";
    private static final String LIMIT = "limit";

    public record Args(int limit) {}

    public Args parse(JsonNode arguments) {
        int limit = AiKolSearchService.DEFAULT_LIMIT;
        if (arguments == null || arguments.isNull()) return new Args(limit);
        if (!arguments.isObject()) throw AiCriteriaValidator.badResponse("search_tool_args");
        Iterator<String> fields = arguments.fieldNames();
        while (fields.hasNext()) {
            if (!LIMIT.equals(fields.next())) throw AiCriteriaValidator.badResponse("search_tool_args");
        }
        JsonNode value = arguments.get(LIMIT);
        if (value != null && !value.isNull()) {
            if (!value.isIntegralNumber() || !value.canConvertToInt()) throw AiCriteriaValidator.badResponse("search_tool_args");
            limit = AiKolSearchService.normalizeLimit(value.intValue());
        }
        return new Args(limit);
    }
}
