package kolbooking.datn.ai.client;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import kolbooking.datn.ai.dto.AiHealthResponse;
import kolbooking.datn.ai.dto.AiPlanning.Plan;
import kolbooking.datn.ai.dto.AiPlanning.Request;
import kolbooking.datn.ai.service.AiCriteriaValidator;
import kolbooking.datn.common.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.time.Duration;

@Slf4j
@Component
public class AiPlannerClient {
    private static final int MAX_RESPONSE_BYTES = 16 * 1024;
    private static final int FAILURE_LIMIT = 3;
    private static final long COOLDOWN_NANOS = Duration.ofSeconds(30).toNanos();
    private final RestClient client;
    private final ObjectMapper json;
    private final boolean configured;
    private final MeterRegistry metrics;
    private int consecutiveFailures;
    private long reopenAt;
    private boolean circuitOpen;
    private boolean probeInFlight;

    public AiPlannerClient(RestClient.Builder builder, ObjectMapper mapper, MeterRegistry metrics,
            @Value("${app.ai-planner.base-url}") String baseUrl,
            @Value("${app.ai-planner.token}") String token,
            @Value("${app.ai-planner.connect-timeout:2s}") Duration connectTimeout,
            @Value("${app.ai-planner.read-timeout:10s}") Duration readTimeout) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(HttpURLConnection connection, String method) throws IOException {
                super.prepareConnection(connection, method);
                connection.setInstanceFollowRedirects(false);
            }
        };
        if (connectTimeout.toMillis() < 1 || readTimeout.toMillis() < 1) throw new IllegalArgumentException("Planner timeouts must be positive");
        requestFactory.setConnectTimeout(connectTimeout);
        requestFactory.setReadTimeout(readTimeout);
        configured = !token.isBlank();
        this.metrics = metrics;
        client = builder.requestFactory(requestFactory).baseUrl(baseUrl).defaultHeader("X-Planner-Token", token).build();
        json = mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                        DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    public Plan plan(Request request) {
        if (!configured) throw unavailable();
        Timer.Sample sample = Timer.start(metrics);
        String outcome = "ok";
        try {
            boolean probe = enterCircuit();
            try {
                Plan plan = call(client.post().uri("/internal/v2/plan").body(request), Plan.class);
                if (plan.intent() == null) {
                    log.warn("ai_planner_rejected reason=missing_intent");
                    throw AiCriteriaValidator.badResponse("planner_missing_intent");
                }
                leaveCircuit(probe, true);
                return plan;
            } catch (RuntimeException failure) {
                leaveCircuit(probe, false);
                throw failure;
            }
        } catch (BusinessException ex) {
            outcome = ex.getErrorCode();
            throw ex;
        } finally {
            sample.stop(Timer.builder("ai.planner.request").tag("outcome", outcome)
                    .publishPercentiles(0.5, 0.95).register(metrics));
        }
    }

    private synchronized boolean enterCircuit() {
        if (!circuitOpen) return false;
        if (System.nanoTime() - reopenAt < 0 || probeInFlight) throw unavailable();
        probeInFlight = true;
        return true;
    }

    private synchronized void leaveCircuit(boolean probe, boolean success) {
        if (circuitOpen && !probe) return;
        probeInFlight = false;
        if (success) {
            circuitOpen = false;
            consecutiveFailures = 0;
        } else if (probe || ++consecutiveFailures >= FAILURE_LIMIT) {
            circuitOpen = true;
            reopenAt = System.nanoTime() + COOLDOWN_NANOS;
        }
    }

    private synchronized boolean isCircuitOpen() { return circuitOpen; }

    public AiHealthResponse health() {
        if (!configured) return new AiHealthResponse("unavailable", "ai-planner");
        if (isCircuitOpen()) return new AiHealthResponse("degraded", "ai-planner");
        try {
            AiHealthResponse probe = call(client.get().uri("/health"), AiHealthResponse.class);
            String status = "ok".equals(probe.status()) ? "ok" : "degraded";
            return new AiHealthResponse(status, "ai-planner");
        } catch (BusinessException ex) {
            return new AiHealthResponse("unavailable", "ai-planner");
        }
    }

    private <T> T call(RestClient.RequestHeadersSpec<?> request, Class<T> responseType) {
        try {
            return request.exchange((ignored, response) -> {
                int status = response.getStatusCode().value();
                if (status == 504) {
                    log.warn("ai_planner_rejected reason=timeout status=504");
                    throw timeout();
                }
                if (status == 422) {
                    // The planner logs the failing check itself; this line only proves which side said no.
                    log.warn("ai_planner_rejected reason=plan_422 status=422");
                    throw AiCriteriaValidator.badResponse("planner_422");
                }
                if (!response.getStatusCode().is2xxSuccessful()) {
                    log.warn("ai_planner_rejected reason=unavailable status={}", status);
                    throw unavailable();
                }
                byte[] bytes = response.getBody().readNBytes(MAX_RESPONSE_BYTES + 1);
                if (bytes.length == 0 || bytes.length > MAX_RESPONSE_BYTES) {
                    log.warn("ai_planner_rejected reason=response_size bytes={}", bytes.length);
                    throw AiCriteriaValidator.badResponse("planner_body_size");
                }
                try {
                    T parsed = json.readValue(bytes, responseType);
                    if (parsed == null) {
                        log.warn("ai_planner_rejected reason=empty_body");
                        throw AiCriteriaValidator.badResponse("planner_empty_body");
                    }
                    return parsed;
                } catch (IOException ignoredParseFailure) {
                    // Duplicate keys, unknown fields and non-2xx-typed bodies land here; the body
                    // itself is never logged because it may echo user data.
                    log.warn("ai_planner_rejected reason=unparseable_body kind={}",
                            ignoredParseFailure.getClass().getSimpleName());
                    throw AiCriteriaValidator.badResponse("planner_unparseable_body");
                }
            });
        } catch (ResourceAccessException ex) {
            for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
                if (cause instanceof SocketTimeoutException) {
                    log.warn("ai_planner_rejected reason=read_timeout");
                    throw timeout();
                }
            }
            log.warn("ai_planner_rejected reason=unreachable");
            throw unavailable();
        } catch (RestClientException ex) {
            for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
                if (cause instanceof SocketTimeoutException) {
                    log.warn("ai_planner_rejected reason=read_timeout");
                    throw timeout();
                }
            }
            log.warn("ai_planner_rejected reason=transport_error");
            throw unavailable();
        }
    }

    private static BusinessException timeout() {
        return new BusinessException("AI phản hồi quá thời gian. Vui lòng thử lại.",
                "AI_SERVICE_TIMEOUT", HttpStatus.GATEWAY_TIMEOUT);
    }

    private static BusinessException unavailable() {
        return new BusinessException("AI hiện chưa sẵn sàng. Vui lòng thử lại sau.",
                "AI_SERVICE_UNAVAILABLE", HttpStatus.BAD_GATEWAY);
    }
}
