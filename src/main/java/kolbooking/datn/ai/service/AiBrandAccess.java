package kolbooking.datn.ai.service;

import kolbooking.datn.brand.domain.BrandProfile;
import kolbooking.datn.brand.domain.BrandProfileStatus;
import kolbooking.datn.brand.repository.BrandProfileRepository;
import kolbooking.datn.common.exception.BusinessException;
import kolbooking.datn.common.util.SecurityUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** BRAND-profile gate shared by the AI endpoints: approved profile, owned by the caller. */
@Component
@RequiredArgsConstructor
public class AiBrandAccess {
    private final BrandProfileRepository brands;

    public long requireApprovedOwnedBrand() {
        long userId = SecurityUtils.currentUserId();
        BrandProfile brand = brands.findByUserId(userId).orElseThrow(AiBrandAccess::notApproved);
        if (brand.getStatus() != BrandProfileStatus.APPROVED || !Long.valueOf(userId).equals(brand.getUserId())) {
            throw notApproved();
        }
        return userId;
    }

    static BusinessException notApproved() {
        return new BusinessException("Hồ sơ brand chưa được duyệt.", "BRAND_PROFILE_NOT_APPROVED", HttpStatus.FORBIDDEN);
    }
}
