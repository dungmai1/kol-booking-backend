package kolbooking.datn.ai.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import kolbooking.datn.ai.dto.AiSearchRequest;
import kolbooking.datn.ai.dto.AiSearchResponse;
import kolbooking.datn.brand.domain.BrandProfile;
import kolbooking.datn.brand.domain.BrandProfileStatus;
import kolbooking.datn.brand.repository.BrandProfileRepository;
import kolbooking.datn.common.exception.BusinessException;
import kolbooking.datn.common.exception.ErrorCode;
import kolbooking.datn.common.util.SecurityUtils;
import kolbooking.datn.kol.dto.KolAiQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.Set;

@Service
@RequiredArgsConstructor
public class AiSearchService {
    /** Canonical field allowlist: any other key in the request body is rejected. */
    private static final Set<String> FIELDS = Set.of("categorySlug", "platforms", "minFollowers", "maxFollowers",
            "minBudgetVnd", "maxBudgetVnd", "city", "country", "gender", "serviceType", "goal", "limit", "preferred");
    private static final Set<String> PREFERRED_FIELDS = Set.of("categorySlug", "platforms", "minFollowers",
            "maxFollowers", "minBudgetVnd", "maxBudgetVnd", "city", "country", "gender", "serviceType");

    private final AiCriteriaResolver resolver;
    private final AiKolSearchService search;
    private final BrandProfileRepository brands;
    private final ObjectMapper json;

    public AiSearchResponse search(JsonNode body) {
        requireApprovedOwnedBrand(SecurityUtils.currentUserId());
        AiSearchRequest request = parse(body);
        KolAiQuery query = resolver.resolve(request);
        AiKolSearchService.Result result = search.search(query,
                request.limit() == null ? AiKolSearchService.DEFAULT_LIMIT : request.limit());
        return new AiSearchResponse(resolver.toPublic(query), result.matches(),
                result.hasMore(), result.rankingScope());
    }

    private void requireApprovedOwnedBrand(long userId) {
        BrandProfile brand = brands.findByUserId(userId).orElseThrow(AiSearchService::notApproved);
        if (brand.getStatus() != BrandProfileStatus.APPROVED || !Long.valueOf(userId).equals(brand.getUserId())) {
            throw notApproved();
        }
    }

    private AiSearchRequest parse(JsonNode body) {
        if (body == null || !body.isObject()) throw invalid();
        body.fieldNames().forEachRemaining(field -> {
            if (!FIELDS.contains(field)) throw invalid();
        });
        JsonNode preferred = body.get("preferred");
        if (preferred != null && !preferred.isNull()) {
            if (!preferred.isObject()) throw invalid();
            preferred.fieldNames().forEachRemaining(field -> {
                if (!PREFERRED_FIELDS.contains(field)) throw invalid();
            });
        }
        try {
            return json.treeToValue(body, AiSearchRequest.class);
        } catch (JsonProcessingException ex) {
            throw invalid();
        }
    }

    private static BusinessException notApproved() {
        return new BusinessException("Hồ sơ brand chưa được duyệt.", "BRAND_PROFILE_NOT_APPROVED", HttpStatus.FORBIDDEN);
    }

    private static BusinessException invalid() {
        return new BusinessException("Yêu cầu tìm KOL không hợp lệ.", ErrorCode.VALIDATION_FAILED,
                HttpStatus.BAD_REQUEST);
    }
}
