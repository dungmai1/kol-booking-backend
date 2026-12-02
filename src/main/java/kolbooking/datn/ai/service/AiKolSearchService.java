package kolbooking.datn.ai.service;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import kolbooking.datn.ai.dto.AiKolMatch;
import kolbooking.datn.ai.service.KolRecommendationRanker.Candidate;
import kolbooking.datn.kol.domain.KolProfile;
import kolbooking.datn.kol.dto.KolAiQuery;
import kolbooking.datn.kol.repository.KolProfileRepository;
import kolbooking.datn.kol.service.KolAiSpecification;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
@RequiredArgsConstructor
public class AiKolSearchService {
    public static final int DEFAULT_LIMIT = 10;
    public static final int MAX_LIMIT = 20;
    public static final String RANKING_SCOPE_SCORE_V1 = "SCORE_V1";

    /**
     * The id sweep that feeds the ranker: deterministic public-quality order, with the ranker doing
     * the actual fit ordering afterwards.
     */
    private static final Sort ID_SWEEP_ORDER = Sort.by(
            Sort.Order.desc("avgRating"), Sort.Order.desc("reviewCount"), Sort.Order.asc("id"));

    private final KolProfileRepository kolProfiles;
    private final AiKolCandidateLoader loader;
    private final KolRecommendationRanker ranker;
    private final AiKolMatchAssembler assembler;
    private final MeterRegistry metrics;

    public record Result(List<AiKolMatch> matches, boolean hasMore, String rankingScope) {}

    /**
     * Required criteria are hard filters applied in SQL. Preferred criteria never filter; they are
     * scored by the ranker. Nothing is widened when the matched set is empty.
     */
    @Transactional(readOnly = true)
    public Result search(KolAiQuery query, int limit) {
        Timer.Sample sql = Timer.start(metrics);
        int size = normalizeLimit(limit);
        List<Long> ids = kolProfiles
                .findAll(KolAiSpecification.matches(query.required()), PageRequest.of(0, size + 1, ID_SWEEP_ORDER))
                .getContent().stream().map(KolProfile::getId).toList();
        boolean hasMore = ids.size() > size;
        List<Long> pageIds = hasMore ? ids.subList(0, size) : ids;

        // Dereference: profiles that stopped being APPROVED/ACTIVE between the id query and this
        // read are dropped; the ranker also drops a match whose hard evidence row is gone.
        AiKolCandidateLoader.Loaded loaded = pageIds.isEmpty()
                ? new AiKolCandidateLoader.Loaded(Map.of()) : loader.load(pageIds);
        sql.stop(Timer.builder("ai.search.sql").publishPercentiles(0.5, 0.95).register(metrics));
        if (pageIds.isEmpty()) return new Result(List.of(), false, RANKING_SCOPE_SCORE_V1);

        List<Candidate> candidates = pageIds.stream()
                .map(loaded.byId()::get).filter(Objects::nonNull).toList();
        List<AiKolMatch> matches = ranker.rank(candidates, query).stream()
                .map(assembler::toMatch).toList();
        return new Result(matches, hasMore, RANKING_SCOPE_SCORE_V1);
    }

    public static int normalizeLimit(int limit) {
        return limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
    }
}
