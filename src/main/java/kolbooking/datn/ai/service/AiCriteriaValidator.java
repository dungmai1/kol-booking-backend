package kolbooking.datn.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import kolbooking.datn.ai.dto.AiPlanning.*;
import kolbooking.datn.ai.service.AiRefinementHints.BudgetScope;
import kolbooking.datn.ai.service.AiRefinementHints.Hints;
import kolbooking.datn.ai.tool.AiToolRegistry;
import kolbooking.datn.ai.tool.KolComparisonTool;
import kolbooking.datn.ai.tool.KolSearchTool;
import kolbooking.datn.common.exception.BusinessException;
import kolbooking.datn.kol.domain.Gender;
import kolbooking.datn.kol.domain.Platform;
import kolbooking.datn.kol.domain.PricingPackageType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Turns one planner plan into the conversation state. The plan is a model output, so a value it
 * spells in an unexpected but unambiguous way (a number as text, a single platform, a field the
 * planner does not know) is normalised or ignored and logged; only a structurally broken plan —
 * no intent, or a tool call this server may not run — ends the turn with AI_SERVICE_BAD_RESPONSE.
 * A turn is never rejected for user data, and no user text or value reaches the log.
 */
@Slf4j
@Component
public class AiCriteriaValidator {
    private static final Set<String> FIELDS = Set.of("categorySlug", "platforms", "minFollowers", "maxFollowers",
            "minBudgetVnd", "maxBudgetVnd", "city", "country", "gender", "serviceType", "goal");
    static final Set<String> GOALS = Set.of("AWARENESS", "ENGAGEMENT", "CONSIDERATION", "CONVERSION", "OTHER");
    private static final Set<String> PRICE_FIELDS = Set.of("minBudgetVnd", "maxBudgetVnd");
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

    /**
     * A validated state update plus the typed tool invocation the planner asked for, if any.
     * {@code fulfilledByMessage} is true when the user's own message supplied criteria the plan
     * omitted, which is what lets a clarification turn still return results.
     */
    public record Applied(State state, KolSearchTool.Args search, KolComparisonTool.Args compare,
                          boolean fulfilledByMessage) {}

    public Applied apply(State prior, Plan plan, List<CategoryOption> catalog) {
        return apply(prior, plan, catalog, Hints.NONE);
    }

    public Applied apply(State prior, Plan plan, List<CategoryOption> catalog, Hints hints) {
        if (plan == null || plan.intent() == null) throw badResponse("missing_intent");
        AiToolRegistry.Invocation invocation = plan.toolCall() == null ? null : tools.validate(plan.toolCall());
        LinkedHashSet<String> slots = new LinkedHashSet<>();
        if (plan.clarificationSlots() != null) {
            for (String slot : plan.clarificationSlots()) {
                if (slot == null || !QUESTIONS.containsKey(slot)) {
                    log.warn("ai_plan_field_ignored field=clarificationSlots reason=unknown_slot");
                    continue;
                }
                slots.add(slot);
            }
        }
        if (plan.intent() == Intent.CLARIFY && slots.isEmpty()) slots.add("REQUIREMENTS");
        if (plan.intent() == Intent.OUT_OF_SCOPE) {
            if (invocation != null) throw badResponse("out_of_scope_tool");
            return new Applied(prior, null, null, false);
        }
        Set<String> slugs = catalog.stream().map(CategoryOption::slug).collect(Collectors.toUnmodifiableSet());
        Map<String, Object> required = unpack(prior.required());
        Map<String, Object> preferred = unpack(prior.preferred());
        Set<String> applied = new HashSet<>();
        boolean scopeQuestion = slots.contains("BUDGET_SCOPE");
        boolean boundsAllowed = !scopeQuestion || hints.budgetScope() == BudgetScope.PER_PACKAGE;
        Delta delta = plan.delta();

        if (delta != null && delta.clear() != null) {
            for (String key : delta.clear()) {
                Path path = path(key);
                if (path == null) continue;
                group(path, required, preferred).remove(path.field());
                applied.add(path.field());
            }
        }
        if (delta != null && delta.set() != null) {
            for (Map.Entry<String, JsonNode> entry : delta.set().entrySet()) {
                Path path = path(entry.getKey());
                if (path == null) continue;
                if (PRICE_FIELDS.contains(path.field()) && !boundsAllowed) {
                    // The plan cannot tell a package price from a campaign total and the message does
                    // not settle it either: keep the question, and never keep the old bound next to it.
                    applied.add(path.field());
                    continue;
                }
                if ("categorySlug".equals(path.field())) {
                    String slug = text(entry.getValue(), 120);
                    if (slug == null || !slugs.contains(slug.toLowerCase(Locale.ROOT))) {
                        slots.add("CATEGORY");
                    } else {
                        group(path, required, preferred).put(path.field(), slug.toLowerCase(Locale.ROOT));
                    }
                    applied.add(path.field());
                    continue;
                }
                Parsed parsed = value(path.field(), entry.getValue());
                if (parsed.value() != null) group(path, required, preferred).put(path.field(), parsed.value());
                if (parsed.reason() != null) {
                    ignore(path.field(), parsed.reason());
                    String slot = slotFor(path.field());
                    if (slot != null) slots.add(slot);
                }
                applied.add(path.field());
            }
        }
        if (scopeQuestion && !boundsAllowed) {
            for (Map<String, Object> criteria : List.of(required, preferred)) {
                criteria.remove("minBudgetVnd");
                criteria.remove("maxBudgetVnd");
            }
        }
        boolean filled = fill(required, hints, slots, applied, slugs, boundsAllowed);
        if (scopeQuestion && boundsAllowed) slots.remove("BUDGET_SCOPE");
        if (hints.budgetScope() == BudgetScope.TOTAL && hints.hasBudget() && !slots.contains("BUDGET_SCOPE")) {
            // A campaign total must not become a package ceiling; ask which one it is.
            slots.add("BUDGET_SCOPE");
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
            if (plan.intent() != requiredIntent || !slots.isEmpty()) throw badResponse("tool_misapplied");
        }
        return new Applied(new State(pack(required), pack(preferred), List.copyOf(slots), prior.selectedIds(),
                prior.brief()), invocation == null ? null : invocation.search(),
                invocation == null ? null : invocation.compare(), filled);
    }

    /**
     * Applies what the message itself states and the plan left out, so a refinement is not answered
     * with the question it just answered and a topic switch does not inherit the old topic's values.
     * A value the plan set in this turn always wins.
     */
    private static boolean fill(Map<String, Object> required, Hints hints, Set<String> slots,
                                Set<String> applied, Set<String> slugs, boolean boundsAllowed) {
        boolean filled = false;
        if (hints.categorySlug() != null && slugs.contains(hints.categorySlug())
                && !applied.contains("categorySlug")
                && !hints.categorySlug().equals(required.get("categorySlug"))) {
            required.put("categorySlug", hints.categorySlug());
            slots.remove("CATEGORY");
            filled = true;
        }
        if (!applied.contains("minFollowers") && hints.minFollowers() != null) {
            required.put("minFollowers", hints.minFollowers());
            filled = true;
        }
        if (!applied.contains("maxFollowers") && hints.maxFollowers() != null) {
            required.put("maxFollowers", hints.maxFollowers());
            filled = true;
        }
        if (hints.hasFollowers() && slots.contains("FOLLOWERS")) {
            Long low = (Long) required.get("minFollowers");
            Long high = (Long) required.get("maxFollowers");
            if (low == null || high == null || low <= high) {
                slots.remove("FOLLOWERS");
                filled = true;
            }
        }
        if (boundsAllowed && hints.hasBudget() && hints.budgetScope() != BudgetScope.TOTAL) {
            if (!applied.contains("minBudgetVnd") && hints.minBudgetVnd() != null) {
                required.put("minBudgetVnd", hints.minBudgetVnd());
                slots.remove("BUDGET");
                filled = true;
            }
            if (!applied.contains("maxBudgetVnd") && hints.maxBudgetVnd() != null) {
                required.put("maxBudgetVnd", hints.maxBudgetVnd());
                slots.remove("BUDGET");
                filled = true;
            }
        }
        if (hints.city() != null && !applied.contains("city") && !hints.city().equals(required.get("city"))) {
            required.put("city", hints.city());
            slots.remove("LOCATION");
            filled = true;
        }
        return filled;
    }

    public List<String> questions(State state) {
        return state.clarificationSlots().stream().map(QUESTIONS::get).toList();
    }

    private static Map<String, Object> group(Path path, Map<String, Object> required, Map<String, Object> preferred) {
        return path.group() == Group.REQUIRED ? required : preferred;
    }

    private static Path path(String key) {
        if (key == null) {
            log.warn("ai_plan_field_ignored field=delta reason=null_key");
            return null;
        }
        String[] fields = key.split("\\.", -1);
        if (fields.length != 2 || !FIELDS.contains(fields[1])) {
            log.warn("ai_plan_field_ignored field=delta reason=unknown_key");
            return null;
        }
        Group group = switch (fields[0]) {
            case "required" -> Group.REQUIRED;
            case "preferred" -> Group.PREFERRED;
            default -> null;
        };
        if (group == null) {
            log.warn("ai_plan_field_ignored field=delta reason=unknown_group");
            return null;
        }
        return new Path(group, fields[1]);
    }

    /** A parsed value, and the reason a part of it was dropped so the turn can ask instead. */
    private record Parsed(Object value, String reason) {
        static Parsed of(Object value) { return new Parsed(value, null); }
        static Parsed dropped(String reason) { return new Parsed(null, reason); }
    }

    /**
     * A value the plan spelled in an unexpected way is normalised, or dropped with the reason and
     * the field's clarification slot: a silently wider search is worse than one more question.
     */
    private static Parsed value(String field, JsonNode node) {
        if (node == null || node.isNull()) return Parsed.dropped("null_value");
        return switch (field) {
            case "platforms" -> platforms(node);
            case "minFollowers", "maxFollowers" -> followers(node);
            case "minBudgetVnd", "maxBudgetVnd" -> money(node);
            case "city" -> label(node, 150);
            case "country" -> label(node, 100);
            case "gender" -> parsedEnum(enumName(Gender.class, node));
            case "serviceType" -> parsedEnum(enumName(PricingPackageType.class, node));
            case "goal" -> goal(node);
            default -> Parsed.dropped("unknown_field");
        };
    }

    private static Parsed parsedEnum(String name) {
        return name == null ? Parsed.dropped("invalid_enum") : Parsed.of(name);
    }

    private static Parsed platforms(JsonNode node) {
        List<JsonNode> items = new ArrayList<>();
        if (node.isArray()) node.forEach(items::add);
        else items.add(node);
        Set<String> names = new LinkedHashSet<>();
        String reason = null;
        for (JsonNode item : items) {
            String name = enumName(Platform.class, item);
            if (name == null) reason = "invalid_platform";
            else names.add(name);
        }
        if (names.isEmpty() || names.size() > Platform.values().length) {
            return Parsed.dropped("invalid_platform");
        }
        return new Parsed(new ArrayList<>(names), reason);
    }

    private static Parsed followers(JsonNode node) {
        if (node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= 0) {
            return Parsed.of(node.longValue());
        }
        String raw = text(node, 24);
        if (raw == null) return Parsed.dropped("invalid_number");
        String cleaned = raw.replace(" ", "");
        if (cleaned.matches("\\d{1,3}([.,]\\d{3})+")) cleaned = cleaned.replace(".", "").replace(",", "");
        if (!cleaned.matches("\\d{1,15}")) return Parsed.dropped("invalid_number");
        return Parsed.of(Long.parseLong(cleaned));
    }

    private static Parsed money(JsonNode node) {
        String raw = node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= 0
                ? Long.toString(node.longValue()) : text(node, 24);
        if (raw == null) return Parsed.dropped("invalid_money");
        String cleaned = raw.replace(" ", "");
        if (cleaned.matches("\\d{1,3}([.,]\\d{3})+")) cleaned = cleaned.replace(".", "").replace(",", "");
        else if (cleaned.matches("\\d+[.,]\\d{1,2}")) cleaned = cleaned.replace(',', '.');
        if (!cleaned.matches("[0-9]{1,13}(\\.[0-9]{1,2})?")) return Parsed.dropped("invalid_money");
        return Parsed.of(new BigDecimal(cleaned).stripTrailingZeros().toPlainString());
    }

    private static Parsed label(JsonNode node, int max) {
        String value = text(node, max);
        return value == null ? Parsed.dropped("invalid_text") : Parsed.of(value);
    }

    private static Parsed goal(JsonNode node) {
        String raw = text(node, 24);
        if (raw == null || !GOALS.contains(raw.toUpperCase(Locale.ROOT))) return Parsed.dropped("invalid_goal");
        return Parsed.of(raw.toUpperCase(Locale.ROOT));
    }

    private static String text(JsonNode node, int max) {
        if (node == null || !node.isTextual()) return null;
        String value = node.textValue().strip();
        if (value.isEmpty() || value.length() > max || value.codePoints().anyMatch(Character::isISOControl))
            return null;
        return value;
    }

    private static <T extends Enum<T>> String enumName(Class<T> type, JsonNode value) {
        String raw = text(value, 24);
        if (raw == null) return null;
        try {
            return Enum.valueOf(type, raw.toUpperCase(Locale.ROOT)).name();
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /** The question a dropped value has to raise, so a wider search is never silent. */
    private static String slotFor(String field) {
        return switch (field) {
            case "categorySlug" -> "CATEGORY";
            case "platforms" -> "PLATFORM";
            case "minFollowers", "maxFollowers" -> "FOLLOWERS";
            case "minBudgetVnd", "maxBudgetVnd" -> "BUDGET";
            case "city", "country" -> "LOCATION";
            case "gender" -> "GENDER";
            case "serviceType" -> "SERVICE_TYPE";
            case "goal" -> "GOAL";
            default -> null;
        };
    }

    private static void ignore(String field, String reason) {
        log.warn("ai_plan_field_ignored field={} reason={}", field, reason);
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

    /** Names the failed check for the server log; the client-facing error stays the same. */
    public static BusinessException badResponse(String reason) {
        log.warn("ai_plan_rejected reason={}", reason);
        return new BusinessException("Phản hồi AI không hợp lệ.", "AI_SERVICE_BAD_RESPONSE", HttpStatus.BAD_GATEWAY);
    }
}
