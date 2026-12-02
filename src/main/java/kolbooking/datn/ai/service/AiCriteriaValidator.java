package kolbooking.datn.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import kolbooking.datn.ai.dto.AiPlanning.*;
import kolbooking.datn.ai.tool.AiToolRegistry;
import kolbooking.datn.ai.tool.KolComparisonTool;
import kolbooking.datn.ai.tool.KolSearchTool;
import kolbooking.datn.common.exception.BusinessException;
import kolbooking.datn.kol.domain.Gender;
import kolbooking.datn.kol.domain.Platform;
import kolbooking.datn.kol.domain.PricingPackageType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class AiCriteriaValidator {
    private static final Set<String> FIELDS = Set.of("categorySlug", "platforms", "minFollowers", "maxFollowers",
            "minBudgetVnd", "maxBudgetVnd", "city", "country", "gender", "serviceType", "goal");
    static final Set<String> GOALS = Set.of("AWARENESS", "ENGAGEMENT", "CONSIDERATION", "CONVERSION", "OTHER");
    private static final Map<String, String> QUESTIONS = Map.ofEntries(
            Map.entry("CATEGORY", "Bạn muốn tìm KOL thuộc danh mục nào?"),
            Map.entry("PLATFORM", "Bạn muốn tìm KOL trên nền tảng nào?"),
            Map.entry("FOLLOWERS", "Bạn muốn số follower nằm trong khoảng nào?"),
            Map.entry("BUDGET", "Ngân sách cho một gói dịch vụ là bao nhiêu VND?"),
            Map.entry("BUDGET_SCOPE", "Đây là ngân sách mỗi gói hay tổng ngân sách chiến dịch?"),
            Map.entry("LOCATION", "Bạn muốn KOL ở thành phố hoặc quốc gia nào?"),
            Map.entry("GENDER", "Bạn có yêu cầu cụ thể về giới tính của KOL không?"),
            Map.entry("SERVICE_TYPE", "Bạn muốn định dạng bài viết, video, livestream, story hay combo?"),
            Map.entry("GOAL", "Mục tiêu chính của chiến dịch là gì?"),
            Map.entry("KOL_REFERENCE", "Bạn muốn nói tới KOL nào?"),
            Map.entry("REQUIREMENTS", "Bạn có thể nêu danh mục, nền tảng hoặc ngân sách mong muốn không?"));

    private enum Group { REQUIRED, PREFERRED }
    private record Path(Group group, String field) {}

    private final AiToolRegistry tools;

    public AiCriteriaValidator(AiToolRegistry tools) {
        this.tools = tools;
    }

    /** A validated state update plus the typed tool invocation the planner asked for, if any. */
    public record Applied(State state, KolSearchTool.Args search, KolComparisonTool.Args compare) {}

    public Applied apply(State prior, Plan plan, List<CategoryOption> catalog) {
        if (plan == null || plan.intent() == null) throw badResponse();
        AiToolRegistry.Invocation invocation = plan.toolCall() == null ? null : tools.validate(plan.toolCall());
        LinkedHashSet<String> slots = new LinkedHashSet<>();
        if (plan.clarificationSlots() != null) {
            for (String slot : plan.clarificationSlots()) {
                if (slot == null || !QUESTIONS.containsKey(slot) || !slots.add(slot)) throw badResponse();
            }
        }
        if (plan.intent() == Intent.CLARIFY && slots.isEmpty()) slots.add("REQUIREMENTS");
        if (plan.intent() == Intent.OUT_OF_SCOPE) {
            if (invocation != null) throw badResponse();
            return new Applied(prior, null, null);
        }
        Set<String> slugs = catalog.stream().map(CategoryOption::slug).collect(Collectors.toUnmodifiableSet());
        Map<String, Object> required = unpack(prior.required());
        Map<String, Object> preferred = unpack(prior.preferred());
        Set<Path> seen = new java.util.HashSet<>();
        Delta delta = plan.delta();
        if (delta != null && delta.clear() != null) {
            for (String key : delta.clear()) {
                Path path = path(key);
                if (!seen.add(path)) throw badResponse();
                if (!slots.contains("BUDGET_SCOPE") || !path.field().endsWith("BudgetVnd")) {
                    group(path, required, preferred).remove(path.field());
                }
            }
        }
        if (delta != null && delta.set() != null) {
            delta.set().forEach((key, node) -> {
                Path path = path(key);
                if (!seen.add(path)) throw badResponse();
                if ("categorySlug".equals(path.field())
                        && !slugs.contains(string(node, 120).toLowerCase(Locale.ROOT))) {
                    slots.add("CATEGORY");
                    return;
                }
                Object value = value(path.field(), node, slugs);
                if (!slots.contains("BUDGET_SCOPE") || !path.field().endsWith("BudgetVnd")) {
                    group(path, required, preferred).put(path.field(), value);
                }
            });
        }
        clarifyBounds(required, prior.required(), slots);
        clarifyBounds(preferred, prior.preferred(), slots);
        if (plan.intent() == Intent.SEARCH && slots.isEmpty() && required.isEmpty() && preferred.isEmpty()) {
            slots.add("REQUIREMENTS");
        }
        // A tool call means "execute now": it may not arrive together with open clarifications or
        // under an intent that does not match the tool, because then its result could not be shown
        // honestly.
        if (invocation != null) {
            Intent requiredIntent = KolSearchTool.NAME.equals(invocation.name()) ? Intent.SEARCH : Intent.COMPARE;
            if (plan.intent() != requiredIntent || !slots.isEmpty()) throw badResponse();
        }
        return new Applied(new State(pack(required), pack(preferred), List.copyOf(slots), prior.selectedIds(),
                prior.brief()),
                invocation == null ? null : invocation.search(),
                invocation == null ? null : invocation.compare());
    }

    public List<String> questions(State state) {
        return state.clarificationSlots().stream().map(QUESTIONS::get).toList();
    }

    private static Map<String, Object> group(Path path, Map<String, Object> required, Map<String, Object> preferred) {
        return path.group() == Group.REQUIRED ? required : preferred;
    }

    private static Path path(String key) {
        if (key == null) throw badResponse();
        String[] fields = key.split("\\.", -1);
        if (fields.length != 2 || !FIELDS.contains(fields[1])) throw badResponse();
        return new Path(switch (fields[0]) {
            case "required" -> Group.REQUIRED;
            case "preferred" -> Group.PREFERRED;
            default -> throw badResponse();
        }, fields[1]);
    }

    private static Object value(String field, JsonNode node, Set<String> slugs) {
        if (node == null || node.isNull()) throw badResponse();
        return switch (field) {
            case "categorySlug" -> {
                String slug = string(node, 120).toLowerCase(Locale.ROOT);
                if (!slugs.contains(slug)) throw badResponse();
                yield slug;
            }
            case "platforms" -> {
                if (!node.isArray() || node.isEmpty() || node.size() > Platform.values().length) throw badResponse();
                Set<String> names = new LinkedHashSet<>();
                for (JsonNode item : node) names.add(enumName(Platform.class, item));
                yield new ArrayList<>(names);
            }
            case "minFollowers", "maxFollowers" -> {
                if (!node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() < 0) throw badResponse();
                yield node.longValue();
            }
            case "minBudgetVnd", "maxBudgetVnd" -> {
                String money = string(node, 16);
                if (!money.matches("[0-9]{1,13}(\\.[0-9]{1,2})?")) throw badResponse();
                yield new BigDecimal(money).stripTrailingZeros().toPlainString();
            }
            case "city" -> string(node, 150);
            case "country" -> string(node, 100);
            case "gender" -> enumName(Gender.class, node);
            case "serviceType" -> enumName(PricingPackageType.class, node);
            case "goal" -> {
                String goal = string(node, 24).toUpperCase(Locale.ROOT);
                if (!GOALS.contains(goal)) throw badResponse();
                yield goal;
            }
            default -> throw badResponse();
        };
    }

    private static String string(JsonNode node, int max) {
        if (node == null || !node.isTextual()) throw badResponse();
        String value = node.textValue().strip();
        if (value.isEmpty() || value.length() > max || value.codePoints().anyMatch(Character::isISOControl))
            throw badResponse();
        return value;
    }

    private static <T extends Enum<T>> String enumName(Class<T> type, JsonNode value) {
        try { return Enum.valueOf(type, string(value, 24).toUpperCase(Locale.ROOT)).name(); }
        catch (IllegalArgumentException ignored) { throw badResponse(); }
    }

    private static void clarifyBounds(Map<String, Object> group, Criteria prior, Set<String> slots) {
        Long lowFollowers = (Long) group.get("minFollowers"), highFollowers = (Long) group.get("maxFollowers");
        if (lowFollowers != null && highFollowers != null && lowFollowers > highFollowers) {
            put(group, "minFollowers", prior.minFollowers());
            put(group, "maxFollowers", prior.maxFollowers());
            slots.add("FOLLOWERS");
        }
        String lowBudget = (String) group.get("minBudgetVnd"), highBudget = (String) group.get("maxBudgetVnd");
        if (lowBudget != null && highBudget != null && new BigDecimal(lowBudget).compareTo(new BigDecimal(highBudget)) > 0) {
            put(group, "minBudgetVnd", prior.minBudgetVnd());
            put(group, "maxBudgetVnd", prior.maxBudgetVnd());
            slots.add("BUDGET");
        }
    }

    private static Map<String, Object> unpack(Criteria c) {
        Map<String, Object> fields = new HashMap<>();
        put(fields, "categorySlug", c.categorySlug()); put(fields, "platforms", c.platforms());
        put(fields, "minFollowers", c.minFollowers()); put(fields, "maxFollowers", c.maxFollowers());
        put(fields, "minBudgetVnd", c.minBudgetVnd()); put(fields, "maxBudgetVnd", c.maxBudgetVnd());
        put(fields, "city", c.city()); put(fields, "country", c.country()); put(fields, "gender", c.gender());
        put(fields, "serviceType", c.serviceType()); put(fields, "goal", c.goal());
        return fields;
    }

    private static void put(Map<String, Object> fields, String key, Object value) {
        if (value == null) fields.remove(key); else fields.put(key, value);
    }

    @SuppressWarnings("unchecked")
    private static Criteria pack(Map<String, Object> f) {
        return new Criteria((String) f.get("categorySlug"), (List<String>) f.get("platforms"),
                (Long) f.get("minFollowers"), (Long) f.get("maxFollowers"), (String) f.get("minBudgetVnd"),
                (String) f.get("maxBudgetVnd"), (String) f.get("city"), (String) f.get("country"),
                (String) f.get("gender"), (String) f.get("serviceType"), (String) f.get("goal"));
    }

    public static BusinessException badResponse() {
        return new BusinessException("Phản hồi AI không hợp lệ.", "AI_SERVICE_BAD_RESPONSE", HttpStatus.BAD_GATEWAY);
    }
}
