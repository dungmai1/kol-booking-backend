package kolbooking.datn.ai.service;

import kolbooking.datn.ai.dto.AiPlanning.Criteria;
import kolbooking.datn.ai.dto.AiPlanning.PublicCriteria;
import kolbooking.datn.ai.dto.AiPlanning.State;
import kolbooking.datn.ai.dto.AiSearchRequest;
import kolbooking.datn.common.domain.Category;
import kolbooking.datn.common.exception.BusinessException;
import kolbooking.datn.common.exception.ErrorCode;
import kolbooking.datn.common.repository.CategoryRepository;
import kolbooking.datn.kol.domain.Gender;
import kolbooking.datn.kol.domain.Platform;
import kolbooking.datn.kol.domain.PricingPackageType;
import kolbooking.datn.kol.dto.KolAiCriteria;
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

    public record Resolved(KolAiCriteria criteria, String goal) {}

    public Resolved resolve(AiSearchRequest request) {
        Set<String> slugs = categories.findAll().stream()
                .map(Category::getSlug).collect(Collectors.toUnmodifiableSet());
        String category = request.categorySlug() == null ? null
                : text(request.categorySlug(), "categorySlug", 120).toLowerCase(Locale.ROOT);
        if (category != null && !slugs.contains(category)) throw invalid("categorySlug không tồn tại");
        Set<Platform> platforms = platforms(request.platforms());
        Long minFollowers = followers(request.minFollowers(), "minFollowers");
        Long maxFollowers = followers(request.maxFollowers(), "maxFollowers");
        if (minFollowers != null && maxFollowers != null && minFollowers > maxFollowers) {
            throw invalid("minFollowers lớn hơn maxFollowers");
        }
        BigDecimal minPrice = money(request.minBudgetVnd(), "minBudgetVnd");
        BigDecimal maxPrice = money(request.maxBudgetVnd(), "maxBudgetVnd");
        if (minPrice != null && maxPrice != null && minPrice.compareTo(maxPrice) > 0) {
            throw invalid("minBudgetVnd lớn hơn maxBudgetVnd");
        }
        String city = text(request.city(), "city", 150);
        String country = text(request.country(), "country", 100);
        Gender gender = enumValue(Gender.class, request.gender(), "gender");
        PricingPackageType serviceType = enumValue(PricingPackageType.class, request.serviceType(), "serviceType");
        String goal = request.goal() == null ? null : text(request.goal(), "goal", 24).toUpperCase(Locale.ROOT);
        if (goal != null && !AiCriteriaValidator.GOALS.contains(goal)) throw invalid("goal không hợp lệ");
        return new Resolved(new KolAiCriteria(category, platforms, minFollowers, maxFollowers, minPrice, maxPrice,
                city, country, gender, serviceType), goal);
    }

    /**
     * Same field precedence as the legacy criteria projection: followers and budget pick the group
     * that carries a bound, the remaining fields fall back from required to preferred.
     */
    public KolAiCriteria fromState(State state) {
        Criteria required = state.required();
        Criteria preferred = state.preferred();
        Criteria followerSource = required.minFollowers() != null || required.maxFollowers() != null
                ? required : preferred;
        Criteria budgetSource = required.minBudgetVnd() != null || required.maxBudgetVnd() != null
                ? required : preferred;
        List<String> platformNames = required.platforms() != null && !required.platforms().isEmpty()
                ? required.platforms() : preferred.platforms();
        return new KolAiCriteria(
                first(required.categorySlug(), preferred.categorySlug()),
                parsePlatforms(platformNames),
                followerSource.minFollowers(),
                followerSource.maxFollowers(),
                parseMoney(budgetSource.minBudgetVnd()),
                parseMoney(budgetSource.maxBudgetVnd()),
                first(required.city(), preferred.city()),
                first(required.country(), preferred.country()),
                parseEnum(Gender.class, first(required.gender(), preferred.gender())),
                parseEnum(PricingPackageType.class, first(required.serviceType(), preferred.serviceType())));
    }

    public PublicCriteria toPublic(KolAiCriteria criteria, String goal) {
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
                goal);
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
