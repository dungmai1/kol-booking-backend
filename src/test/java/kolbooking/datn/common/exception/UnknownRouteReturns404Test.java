package kolbooking.datn.common.exception;

import kolbooking.datn.auth.security.AppUserDetailsService;
import kolbooking.datn.auth.service.JwtService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * An unknown API route must answer 404 inside the ApiResponse envelope, not 500
 * (prod check F2: {@code GET /api/v1/totally-unknown-endpoint} → 500 INTERNAL_ERROR).
 *
 * <p>Runs on the real MVC stack, static resource mapping included, so the dispatched
 * exception is the one production raises ({@code NoResourceFoundException}), not a
 * hand-built one.
 */
@WebMvcTest(controllers = UnknownRouteReturns404Test.Probe.class)
@AutoConfigureMockMvc(addFilters = false)
class UnknownRouteReturns404Test {

    @Autowired MockMvc mockMvc;

    // JwtAuthenticationFilter is a @Component, so the web slice instantiates it.
    @MockitoBean JwtService jwtService;
    @MockitoBean AppUserDetailsService userDetailsService;

    @Test
    void unknownRouteAnswers404InApiEnvelope() throws Exception {
        mockMvc.perform(get("/api/v1/totally-unknown-endpoint"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value(ErrorCode.RESOURCE_NOT_FOUND));
    }

    @RestController
    static class Probe {
        @GetMapping("/api/v1/probe")
        String probe() {
            return "ok";
        }
    }
}
