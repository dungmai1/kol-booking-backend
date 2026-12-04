package kolbooking.datn.ai.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import kolbooking.datn.ai.dto.AiSearchCriteria;
import kolbooking.datn.ai.service.AiCriteriaValidator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Typed compare tool. Arguments are an allowlist: {@code kolIds} (2-4 distinct ids from the
 * session shortlist) and an optional canonical criteria block used only for scoring. Ids are
 * validated against the shortlist by the dispatcher, never trusted from the model.
 */
@Component
@RequiredArgsConstructor
public class KolComparisonTool {
    public static final String NAME = "compare_kols";
    private static final Set<String> FIELDS = Set.of("kolIds", "criteria");
    private static final Set<String> CRITERIA_FIELDS = Set.of("categorySlug", "platforms", "minFollowers",
            "maxFollowers", "minBudgetVnd", "maxBudgetVnd", "city", "country", "gender", "serviceType");

    private final ObjectMapper json;

    public record Args(List<Long> kolIds, AiSearchCriteria criteria) {}

    public Args parse(JsonNode arguments) {
        if (arguments == null || !arguments.isObject()) throw AiCriteriaValidator.badResponse("comparison_tool_args");
        Iterator<String> fields = arguments.fieldNames();
        while (fields.hasNext()) {
            if (!FIELDS.contains(fields.next())) throw AiCriteriaValidator.badResponse("comparison_tool_args");
        }
        JsonNode idsNode = arguments.get("kolIds");
        if (idsNode == null || !idsNode.isArray() || idsNode.size() < 2 || idsNode.size() > 4) {
            throw AiCriteriaValidator.badResponse("comparison_tool_args");
        }
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        for (JsonNode node : idsNode) {
            if (!node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() <= 0) {
                throw AiCriteriaValidator.badResponse("comparison_tool_args");
            }
            if (!ids.add(node.longValue())) throw AiCriteriaValidator.badResponse("comparison_tool_args");
        }
        JsonNode criteriaNode = arguments.get("criteria");
        AiSearchCriteria criteria = null;
        if (criteriaNode != null && !criteriaNode.isNull()) {
            if (!criteriaNode.isObject()) throw AiCriteriaValidator.badResponse("comparison_tool_args");
            Iterator<String> criteriaFields = criteriaNode.fieldNames();
            while (criteriaFields.hasNext()) {
                if (!CRITERIA_FIELDS.contains(criteriaFields.next())) throw AiCriteriaValidator.badResponse("comparison_tool_args");
            }
            try {
                criteria = json.treeToValue(criteriaNode, AiSearchCriteria.class);
            } catch (JsonProcessingException ex) {
                throw AiCriteriaValidator.badResponse("comparison_tool_args");
            }
        }
        return new Args(List.copyOf(ids), criteria);
    }
}
