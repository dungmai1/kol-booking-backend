package kolbooking.datn.ai.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import kolbooking.datn.ai.dto.AiPlanning.*;
import kolbooking.datn.common.exception.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

@ExtendWith(OutputCaptureExtension.class)
class AiPlannerClientTest {
    private HttpServer server;
    private final String token = UUID.randomUUID().toString();

    @BeforeEach void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    @AfterEach void stop() { server.stop(0); }

    @Test void sendsPrivateHeaderAndValidatesResponse() {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/internal/v2/plan", exchange -> {
            calls.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean valid = token.equals(exchange.getRequestHeaders().getFirst("X-Planner-Token"))
                    && body.contains("\"schemaVersion\":2") && !body.contains("brandId");
            byte[] bytes = """
                    {"intent":"SEARCH","clarificationSlots":[]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(valid ? 200 : 403, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        assertThat(client(Duration.ofSeconds(2)).plan(request()).intent()).isEqualTo(Intent.SEARCH);
        assertThat(calls.get()).isOne();
    }

    @Test void malformedSuccessIsNotForwardedOrRetried() {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/internal/v2/plan", exchange -> {
            calls.incrementAndGet();
            byte[] bytes = """
                    {"intent":"SEARCH","injected":"private"}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        assertThatThrownBy(() -> client(Duration.ofSeconds(2)).plan(request()))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("AI_SERVICE_BAD_RESPONSE"));
        assertThat(calls.get()).isOne();
    }

    @Test void plannerRejectionIsLoggedWithItsStatusOnly(CapturedOutput output) {
        server.createContext("/internal/v2/plan", exchange -> {
            byte[] bytes = """
                    {"error":{"code":"PLANNER_BAD_RESPONSE"},"detail":"private provider text"}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(422, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        assertThatThrownBy(() -> client(Duration.ofSeconds(2)).plan(request()))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("AI_SERVICE_BAD_RESPONSE"));
        assertThat(output).contains("ai_planner_rejected reason=plan_422 status=422");
        assertThat(output).doesNotContain("private provider text");
    }

    @Test void delayedResponseHitsReadTimeout() {
        server.createContext("/internal/v2/plan", exchange -> {
            try { Thread.sleep(400); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            finally { exchange.close(); }
        });
        assertThatThrownBy(() -> client(Duration.ofMillis(60)).plan(request()))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("AI_SERVICE_TIMEOUT"));
    }

    @Test void repeatedUpstreamErrorsOpenCircuitWithoutAdditionalNetworkCalls() {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/internal/v2/plan", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        var client = client(Duration.ofSeconds(2));
        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> client.plan(request())).isInstanceOfSatisfying(BusinessException.class,
                    e -> assertThat(e.getErrorCode()).isEqualTo("AI_SERVICE_UNAVAILABLE"));
        }
        assertThat(calls.get()).isEqualTo(3);
        assertThat(client.health().status()).isEqualTo("degraded");
    }

    private static Request request() { return new Request(2, UUID.randomUUID(), "vi-VN", "Tìm beauty", State.empty(), List.of()); }
    private AiPlannerClient client(Duration readTimeout) {
        return new AiPlannerClient(RestClient.builder(), new ObjectMapper(), new SimpleMeterRegistry(),
                "http://127.0.0.1:" + server.getAddress().getPort(),
                token, Duration.ofSeconds(1), readTimeout);
    }
}
