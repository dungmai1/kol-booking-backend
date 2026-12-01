package kolbooking.datn.auth.service;

import io.jsonwebtoken.Claims;
import kolbooking.datn.auth.domain.AppUser;
import kolbooking.datn.auth.domain.Role;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class JwtServiceTest {

    /** Same dev-only default secret as application.properties (decodes to 256+ bits). */
    private static final String SECRET =
            "dGhpcy1pcy1hLXZlcnktbG9uZy1zZWNyZXQta2V5LWZvci1kZXYtb25seS1kb250LXVzZS1pbi1wcm9kdWN0aW9u";

    private final JwtService jwtService = new JwtService(SECRET, 900, 604800);

    @Test
    void generateRefreshToken_sameUserTwiceInOneSecond_returnsDistinctValidTokens() {
        AppUser user = AppUser.builder()
                .id(7L)
                .email("user7@example.com")
                .role(Role.KOL)
                .build();

        String first = jwtService.generateRefreshToken(user);
        String second = jwtService.generateRefreshToken(user);

        // refresh_token.token has a UNIQUE constraint: two byte-identical tokens
        // issued in the same wall-clock second make the second insert fail (HTTP 500).
        assertNotEquals(first, second,
                "Two refresh tokens for the same user in the same second must differ");

        for (String token : new String[]{first, second}) {
            Claims claims = jwtService.parseAndValidate(token).getPayload();
            assertEquals("7", claims.getSubject());
            assertEquals("refresh", claims.get("type", String.class));
        }
    }
}
