package kolbooking.datn.auth.service;

import kolbooking.datn.auth.domain.AppUser;
import kolbooking.datn.auth.domain.Role;
import kolbooking.datn.auth.domain.UserStatus;
import kolbooking.datn.auth.dto.LoginRequest;
import kolbooking.datn.auth.repository.AppUserRepository;
import kolbooking.datn.auth.repository.RefreshTokenRepository;
import kolbooking.datn.auth.repository.VerificationTokenRepository;
import kolbooking.datn.common.exception.BusinessException;
import kolbooking.datn.common.exception.ErrorCode;
import kolbooking.datn.kol.service.KolProfileService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

/**
 * Prod check F4: a banned account must read a Vietnamese message at login, while the
 * {@code ACCOUNT_BANNED} code and 403 status stay what the frontend branches on
 * ({@code lib/api/client.ts}).
 */
@ExtendWith(MockitoExtension.class)
class AuthServiceBannedLoginTest {

    @Mock AppUserRepository userRepository;
    @Mock RefreshTokenRepository refreshTokenRepository;
    @Mock VerificationTokenRepository verificationTokenRepository;
    @Mock PasswordEncoder passwordEncoder;
    @Mock JwtService jwtService;
    @Mock EmailService emailService;
    @Mock KolProfileService kolProfileService;

    @InjectMocks AuthService authService;

    @Test
    void bannedAccountGetsVietnameseMessageAndSameErrorCode() {
        AppUser banned = AppUser.builder()
                .email("banned@example.com")
                .passwordHash("hashed")
                .role(Role.BRAND)
                .status(UserStatus.BANNED)
                .emailVerified(true)
                .build();
        when(userRepository.findByEmail("banned@example.com")).thenReturn(Optional.of(banned));
        when(passwordEncoder.matches("password123", "hashed")).thenReturn(true);

        assertThatThrownBy(() -> authService.login(new LoginRequest("banned@example.com", "password123")))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.ACCOUNT_BANNED);
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                    assertThat(ex.getMessage()).contains("bị cấm");
                });
    }
}
