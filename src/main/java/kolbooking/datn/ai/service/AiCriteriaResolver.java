package kolbooking.datn.ai.service;

import kolbooking.datn.ai.dto.AiPlanning.Criteria;
import kolbooking.datn.ai.dto.AiPlanning.PublicCriteria;
import kolbooking.datn.ai.dto.AiPlanning.State;
import kolbooking.datn.ai.dto.AiSearchCriteriaInput;
import kolbooking.datn.ai.dto.AiSearchRequest;
import kolbooking.datn.common.domain.Category;
import kolbooking.datn.common.exception.BusinessException;
import kolbooking.datn.common.exception.ErrorCode;
import kolbooking.datn.common.repository.CategoryRepository;
import kolbooking.datn.kol.domain.Gender;
import kolbooking.datn.kol.domain.Platform;
import kolbooking.datn.kol.domain.PricingPackageType;
import kolbooking.datn.kol.dto.KolAiCriteria;
import kolbooking.datn.kol.dto.KolAiQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
public class AiCriteriaResolver {
    private final CategoryRepository categories;

    public KolAiQuery resolve(AiSearchRequest request) {
        Set<String> slugs = slugs();
        String goal = request.goal() == null ? null : text(request.goal(), "goal", 24).toUpperCase(Locale.ROOT);
        if (goal != null && !AiCriteriaValidator.GOALS.contains(goal)) throw invalid("goal không hợp lệ");
        return new KolAiQuery(criteria(request, slugs),
                request.preferred() == null ? null : criteria(request.preferred(), slugs), goal);
    }

    public KolAiCriteria resolveCriteria(AiSearchCriteriaInput source) {
        return criteria(source, slugs());
    }

    /**
     * Merges the session's required and preferred criteria into one soft set for comparison
     * scoring: nothing filters here, so required values only win field precedence.
     */
    public static KolAiCriteria mergeForScoring(KolAiCriteria required, KolAiCriteria preferred) {
        KolAiCriteria followers = required.minFollowers() != null || required.maxFollowers() != null
                ? required : preferred;
        KolAiCriteria budget = required.minPrice() != null || required.maxPrice() != null
                ? required : preferred;
        return new KolAiCriteria(
                first(required.categorySlug(), preferred.categorySlug()),
                required.platforms().isEmpty() ? preferred.platforms() : required.platforms(),
                followers.minFollowers(),
                followers.maxFollowers(),
                budget.minPrice(),
                budget.maxPrice(),
                first(required.city(), preferred.city()),
                first(required.country(), preferred.country()),
                required.gender() != null ? required.gender() : preferred.gender(),
                required.serviceType() != null ? required.serviceType() : preferred.serviceType());
    }

    private Set<String> slugs() {
        return categories.findAll().stream().map(Category::getSlug).collect(Collectors.toUnmodifiableSet());
    }

    private static KolAiCriteria criteria(AiSearchCriteriaInput source, Set<String> slugs) {
        String category = source.categorySlug() == null ? null
                : text(source.categorySlug(), "categorySlug", 120).toLowerCase(Locale.ROOT);
        if (category != null && !slugs.contains(category)) throw invalid("categorySlug không tồn tại");
        Set<Platform> platforms = platforms(source.platforms());
        Long minFollowers = followers(source.minFollowers(), "minFollowers");
        Long maxFollowers = followers(source.maxFollowers(), "maxFollowers");
        if (minFollowers != null && maxFollowers != null && minFollowers > maxFollowers) {
            throw invalid("minFollowers lớn hơn maxFollowers");
        }
        BigDecimal minPrice = money(source.minBudgetVnd(), "minBudgetVnd");
        BigDecimal maxPrice = money(source.maxBudgetVnd(), "maxBudgetVnd");
        if (minPrice != null && maxPrice != null && minPrice.compareTo(maxPrice) > 0) {
            throw invalid("minBudgetVnd lớn hơn maxBudgetVnd");
        }
        return new KolAiCriteria(category, platforms, minFollowers, maxFollowers, minPrice, maxPrice,
                text(source.city(), "city", 150), text(source.country(), "country", 100),
                enumValue(Gender.class, source.gender(), "gender"),
                enumValue(PricingPackageType.class, source.serviceType(), "serviceType"));
    }

    /**
     * Required stays a hard filter, preferred stays soft. Nothing is merged here: the ranker scores
     * preferred criteria and can only do that if the split survives.
     */
    public KolAiQuery fromState(State state) {
        Criteria required = state.required();
        Criteria preferred = state.preferred();
        return new KolAiQuery(criteria(required), criteria(preferred),
                first(required.goal(), preferred.goal()));
    }

    private static KolAiCriteria criteria(Criteria source) {
        return new KolAiCriteria(
                source.categorySlug(),
                parsePlatforms(source.platforms()),
                source.minFollowers(),
                source.maxFollowers(),
                parseMoney(source.minBudgetVnd()),
                parseMoney(source.maxBudgetVnd()),
                source.city(),
                source.country(),
                parseEnum(Gender.class, source.gender()),
                parseEnum(PricingPackageType.class, source.serviceType()));
    }

    public PublicCriteria toPublic(KolAiQuery query) {
        KolAiCriteria criteria = query.required();
        return new PublicCriteria(
                criteria.categorySlug(),
                criteria.platforms().stream().map(Enum::name).sorted().toList(),
                decimal(criteria.minFollowers()),
                decimal(criteria.maxFollowers()),
                money(criteria.minPrice()),
                money(criteria.maxPrice()),
                criteria.city(),
                criteria.country(),
                criteria.gender() == null ? null : criteria.gender().name(),
                criteria.serviceType() == null ? null : criteria.serviceType().name(),
                query.goal());
    }

    private static Set<Platform> platforms(List<String> values) {
        if (values == null) return Set.of();
        if (values.size() > Platform.values().length) throw invalid("platforms quá nhiều");
        Set<Platform> platforms = new LinkedHashSet<>();
        for (String value : values) {
            Platform platform = enumValue(Platform.class, value, "platforms");
            if (!platforms.add(platform)) throw invalid("platforms bị trùng");
        }
        return platforms;
    }

    private static Set<Platform> parsePlatforms(List<String> values) {
        if (values == null) return Set.of();
        return values.stream().map(name -> Platform.valueOf(name)).collect(Collectors.toUnmodifiableSet());
    }

    private static Long followers(Long value, String field) {
        if (value != null && value < 0) throw invalid(field + " không hợp lệ");
        return value;
    }

    private static BigDecimal money(BigDecimal value, String field) {
        if (value == null) return null;
        BigDecimal normalized = value.stripTrailingZeros();
        if (normalized.signum() < 0 || normalized.scale() > 2 || normalized.precision() - normalized.scale() > 13) {
            throw invalid(field + " không hợp lệ");
        }
        return normalized;
    }

    private static BigDecimal parseMoney(String value) {
        return value == null ? null : new BigDecimal(value);
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> type, String value) {
        return value == null ? null : Enum.valueOf(type, value);
    }

    private static String text(String value, String field, int max) {
        if (value == null) return null;
        String trimmed = value.strip();
        if (trimmed.isEmpty() || trimmed.length() > max || trimmed.codePoints().anyMatch(Character::isISOControl)) {
            throw invalid(field + " không hợp lệ");
        }
        return trimmed;
    }

    private static <E extends Enum<E>> E enumValue(Class<E> type, String value, String field) {
        if (value == null) return null;
        try {
            return Enum.valueOf(type, text(value, field, 24).toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            throw invalid(field + " không hợp lệ");
        }
    }

    private static <T> T first(T required, T preferred) {
        return required != null ? required : preferred;
    }

    private static String decimal(Long value) {
        return value == null ? null : value.toString();
    }

    private static String money(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros().toPlainString();
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(message, ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST);
    }
}
