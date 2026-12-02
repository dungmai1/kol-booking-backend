package kolbooking.datn.ai.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import kolbooking.datn.ai.dto.AiComparisonCell;
import kolbooking.datn.ai.dto.AiComparisonResponse;
import kolbooking.datn.ai.dto.AiComparisonRow;
import kolbooking.datn.ai.dto.AiKolMatch;
import kolbooking.datn.ai.dto.AiSearchCriteria;
import kolbooking.datn.ai.service.KolRecommendationRanker.Candidate;
import kolbooking.datn.ai.service.KolRecommendationRanker.Ranked;
import kolbooking.datn.common.exception.BusinessException;
import kolbooking.datn.common.exception.ErrorCode;
import kolbooking.datn.kol.dto.KolAiCriteria;
import kolbooking.datn.kol.dto.KolAiQuery;
import kolbooking.datn.kol.repository.KolAiReadRepository.ChannelRow;
import kolbooking.datn.kol.repository.KolAiReadRepository.PackageRow;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class AiComparisonService {
    private static final Set<String> FIELDS = Set.of("kolIds", "criteria");
    private static final Set<String> CRITERIA_FIELDS = Set.of("categorySlug", "platforms", "minFollowers",
            "maxFollowers", "minBudgetVnd", "maxBudgetVnd", "city", "country", "gender", "serviceType");

    private final AiBrandAccess brandAccess;
    private final AiCriteriaResolver resolver;
    private final AiKolCandidateLoader loader;
    private final KolRecommendationRanker ranker;
    private final AiKolMatchAssembler assembler;
    private final ObjectMapper json;

    public record CompareRequest(List<Long> kolIds, KolAiCriteria criteria) {}

    @Transactional(readOnly = true)
    public AiComparisonResponse compare(JsonNode body) {
        brandAccess.requireApprovedOwnedBrand();
        CompareRequest request = parse(body);
        return compare(request.kolIds(), request.criteria());
    }

    /**
     * Ids are dereferenced fresh on every call: a KOL that is no longer APPROVED/ACTIVE makes the
     * whole request a single generic 404, without saying which id failed.
     */
    @Transactional(readOnly = true)
    public AiComparisonResponse compare(List<Long> kolIds, KolAiCriteria criteria) {
        if (kolIds == null || new LinkedHashSet<>(kolIds).size() != kolIds.size()) {
            throw invalid();
        }
        AiKolCandidateLoader.Loaded loaded = loader.load(kolIds);
        if (loaded.size() != kolIds.size()) throw notFound();

        List<Candidate> candidates = kolIds.stream().map(loaded.byId()::get).toList();
        KolAiQuery query = new KolAiQuery(KolAiCriteria.empty(), criteria, null);
        Map<Long, Ranked> ranked = ranker.rank(candidates, query).stream()
                .collect(Collectors.toMap(item -> item.candidate().row().kolId(), Function.identity()));

        boolean scored = criteria != null && !criteria.isEmpty();
        List<AiKolMatch> columns = candidates.stream()
                .map(candidate -> {
                    Ranked match = ranked.get(candidate.row().kolId());
                    if (!scored) {
                        // No criteria means no evidence was used for scoring; keep the column
                        // display neutral instead of showing a price-driven channel as "matched".
                        match = new Ranked(match.candidate(), match.score(), match.coverage(), match.tied(),
                                match.reasonCodes(), match.missingSignals(), match.reason(), null, null);
                    }
                    return assembler.toMatch(match);
                })
                .toList();
        List<AiComparisonRow> rows = rows(candidates, criteria, ranked);
        List<String> missing = rows.stream()
                .filter(row -> row.cells().stream().anyMatch(cell -> cell.value() == null))
                .map(AiComparisonRow::key)
                .toList();
        String scope = criteria == null || criteria.isEmpty() ? null : AiKolSearchService.RANKING_SCOPE_SCORE_V1;
        return new AiComparisonResponse(columns, rows, missing, scope);
    }

    public CompareRequest parse(JsonNode body) {
        if (body == null || !body.isObject()) throw invalid();
        body.fieldNames().forEachRemaining(field -> {
            if (!FIELDS.contains(field)) throw invalid();
        });
        JsonNode idsNode = body.get("kolIds");
        if (idsNode == null || !idsNode.isArray() || idsNode.size() < 2 || idsNode.size() > 4) throw invalid();
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        for (JsonNode node : idsNode) {
            if (!node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() <= 0) throw invalid();
            if (!ids.add(node.longValue())) throw invalid();
        }
        JsonNode criteriaNode = body.get("criteria");
        if (criteriaNode != null && !criteriaNode.isNull()) {
            if (!criteriaNode.isObject()) throw invalid();
            criteriaNode.fieldNames().forEachRemaining(field -> {
                if (!CRITERIA_FIELDS.contains(field)) throw invalid();
            });
        }
        AiSearchCriteria criteria;
        try {
            criteria = criteriaNode == null || criteriaNode.isNull()
                    ? null : json.treeToValue(criteriaNode, AiSearchCriteria.class);
        } catch (JsonProcessingException ex) {
            throw invalid();
        }
        return new CompareRequest(List.copyOf(ids),
                criteria == null ? null : resolver.resolveCriteria(criteria));
    }

    private List<AiComparisonRow> rows(List<Candidate> candidates, KolAiCriteria criteria, Map<Long, Ranked> ranked) {
        List<AiComparisonRow> rows = new ArrayList<>();
        rows.add(row("followers", "Người theo dõi", "follower", candidates.stream()
                .map(candidate -> {
                    ChannelRow channel = primaryChannel(candidate);
                    return channel == null
                            ? new AiComparisonCell(candidate.row().kolId(), null, null, "Chưa có kênh")
                            : new AiComparisonCell(candidate.row().kolId(),
                                    BigDecimal.valueOf(channel.followers()),
                                    channel.platform().toLowerCase(Locale.ROOT), null);
                }).toList(), true));
        rows.add(engagementRow(candidates));
        rows.add(row("priceFrom", "Giá từ", "VND", candidates.stream()
                .map(candidate -> {
                    PackageRow pricing = cheapestPackage(candidate);
                    return pricing == null
                            ? new AiComparisonCell(candidate.row().kolId(), null, null, "Chưa có gói dịch vụ")
                            : new AiComparisonCell(candidate.row().kolId(), pricing.price(), null, null);
                }).toList(), false));
        rows.add(row("rating", "Đánh giá", "/5", candidates.stream()
                .map(candidate -> candidate.row().reviewCount() <= 0 || candidate.row().avgRating() == null
                        ? new AiComparisonCell(candidate.row().kolId(), null, null, "Chưa có đánh giá")
                        : new AiComparisonCell(candidate.row().kolId(), candidate.row().avgRating(), null, null))
                .toList(), true));
        rows.add(row("completedBookings", "Booking đã hoàn thành", "booking", candidates.stream()
                .map(candidate -> new AiComparisonCell(candidate.row().kolId(),
                        BigDecimal.valueOf(candidate.completedBookings()), null, null))
                .toList(), true));
        if (criteria != null && !criteria.isEmpty()) {
            rows.add(row("matchScore", "Điểm phù hợp", "điểm", candidates.stream()
                    .map(candidate -> {
                        Ranked match = ranked.get(candidate.row().kolId());
                        return match == null || match.score() == null
                                ? new AiComparisonCell(candidate.row().kolId(), null, null,
                                        "Chưa đủ dữ liệu để chấm điểm")
                                : new AiComparisonCell(candidate.row().kolId(),
                                        BigDecimal.valueOf(match.score()), null, null);
                    }).toList(), true));
        }
        return rows;
    }

    private AiComparisonRow engagementRow(List<Candidate> candidates) {
        List<AiComparisonCell> cells = candidates.stream().map(candidate -> {
            ChannelRow channel = primaryChannel(candidate);
            if (channel == null) {
                return new AiComparisonCell(candidate.row().kolId(), null, null, "Chưa có kênh");
            }
            Double ratio = AiKolMatchAssembler.engagementRatio(channel.engagementRate());
            if (ratio == null) {
                return new AiComparisonCell(candidate.row().kolId(), null,
                        channel.platform().toLowerCase(Locale.ROOT), "Chưa có dữ liệu engagement");
            }
            BigDecimal percent = BigDecimal.valueOf(ratio).multiply(BigDecimal.valueOf(100))
                    .setScale(2, RoundingMode.HALF_UP);
            return new AiComparisonCell(candidate.row().kolId(), percent,
                    channel.platform().toLowerCase(Locale.ROOT), null);
        }).toList();
        Set<String> platforms = cells.stream()
                .filter(cell -> cell.value() != null)
                .map(AiComparisonCell::platform)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (platforms.size() > 1) {
            return new AiComparisonRow("engagementRate", "Tỷ lệ tương tác", "%", false, null,
                    "Các KOL ở nền tảng khác nhau — không so sánh trực tiếp engagement.", cells);
        }
        return row("engagementRate", "Tỷ lệ tương tác", "%", cells, true);
    }

    private static AiComparisonRow row(String key, String label, String unit,
                                       List<AiComparisonCell> cells, boolean higherIsBetter) {
        List<AiComparisonCell> valued = cells.stream().filter(cell -> cell.value() != null).toList();
        boolean comparable = valued.size() >= 2;
        Long best = null;
        String note = comparable ? null : "Chưa đủ dữ liệu để so sánh.";
        if (comparable) {
            BigDecimal target = valued.stream().map(AiComparisonCell::value)
                    .reduce((left, right) -> higherIsBetter ? left.max(right) : left.min(right))
                    .orElse(null);
            List<Long> bestIds = valued.stream()
                    .filter(cell -> cell.value().compareTo(target) == 0)
                    .map(AiComparisonCell::kolId)
                    .toList();
            if (bestIds.size() == 1) best = bestIds.get(0);
            else note = "Ngang nhau ở chỉ số này.";
        }
        return new AiComparisonRow(key, label, unit, comparable, best, note, cells);
    }

    private static ChannelRow primaryChannel(Candidate candidate) {
        return candidate.channels().stream()
                .max(Comparator.comparingLong(ChannelRow::followers).thenComparingLong(ChannelRow::id))
                .orElse(null);
    }

    private static PackageRow cheapestPackage(Candidate candidate) {
        return candidate.packages().stream()
                .min(Comparator.comparing(PackageRow::price).thenComparingLong(PackageRow::id))
                .orElse(null);
    }

    private static BusinessException invalid() {
        return new BusinessException("Yêu cầu so sánh không hợp lệ.", ErrorCode.VALIDATION_FAILED,
                HttpStatus.BAD_REQUEST);
    }

    private static BusinessException notFound() {
        return new BusinessException("Không tìm thấy KOL.", "KOL_NOT_FOUND", HttpStatus.NOT_FOUND);
    }
}
