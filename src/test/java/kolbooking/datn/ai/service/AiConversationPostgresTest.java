package kolbooking.datn.ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import kolbooking.datn.ai.dto.AiPlanning.State;
import kolbooking.datn.ai.repository.AiConversationRepository;
import kolbooking.datn.common.exception.BusinessException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

@SpringJUnitConfig(AiConversationPostgresTest.Config.class)
@EnabledIfEnvironmentVariable(named = "AI_PHASE1_DISPOSABLE_DB", matches = "true")
class AiConversationPostgresTest {
    @Autowired AiConversationService conversations;
    @Autowired JdbcClient db;
    @Autowired MutableClock clock;

    @BeforeAll static void migrate(@Autowired DataSource ds) { Flyway.configure().dataSource(ds).load().migrate(); }
    @BeforeEach void resetClock() { clock.at = Instant.parse("2026-06-01T10:00:00Z"); }

    @Test void ownershipAndTypedExpirySurvivePurgeOnlyForTombstoneWindow() {
        long owner = seed("APPROVED"), other = seed("APPROVED");
        String id = create(owner);
        expect(() -> conversations.begin(id, other), "CONVERSATION_NOT_FOUND");
        clock.advance(Duration.ofHours(24));
        conversations.purge();
        expect(() -> conversations.begin(id, owner), "CONVERSATION_EXPIRED");
        expect(() -> conversations.begin(id, other), "CONVERSATION_NOT_FOUND");
        assertThat(db.sql("SELECT state IS NULL FROM ai_conversation WHERE id = ?").param(UUID.fromString(id))
                .query(Boolean.class).single()).isTrue();
        clock.advance(Duration.ofHours(24));
        conversations.purge();
        expect(() -> conversations.begin(id, owner), "CONVERSATION_NOT_FOUND");
    }

    @Test void approvalGateRejectsExistingButUnapprovedProfiles() {
        for (String status : new String[]{"DRAFT", "PENDING_REVIEW", "REJECTED"}) {
            long owner = seed(status);
            expect(() -> conversations.begin(null, owner), "BRAND_PROFILE_NOT_APPROVED");
        }
    }

    @Test void concurrentNewTurnsEvictExactlyOneAndKeepLeasedOldest() throws Exception {
        long owner = seed("APPROVED");
        String oldest = create(owner);
        clock.advance(Duration.ofSeconds(1));
        String second = create(owner);
        for (int i = 0; i < 7; i++) {
            clock.advance(Duration.ofSeconds(1));
            create(owner);
        }
        var lease = conversations.begin(oldest, owner);
        var a = conversations.begin(null, owner);
        var b = conversations.begin(null, owner);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var fa = pool.submit(() -> conversations.complete(a, State.empty()));
            var fb = pool.submit(() -> conversations.complete(b, State.empty()));
            fa.get(5, TimeUnit.SECONDS);
            fb.get(5, TimeUnit.SECONDS);
        }
        assertThat(db.sql("SELECT count(*) FROM ai_conversation WHERE user_id = ? AND terminated_at IS NULL")
                .param(owner).query(Long.class).single()).isEqualTo(10L);
        expect(() -> conversations.begin(second, owner), "CONVERSATION_EVICTED");
        conversations.complete(lease, State.empty());
    }

    @Test void staleLeaseCannotOverwriteOrReleaseNewTurnAndIdleCannotExceedHardCap() {
        long owner = seed("APPROVED");
        Instant hard = clock.instant().plus(Duration.ofDays(7));
        String id = create(owner);
        var stale = conversations.begin(id, owner);
        clock.advance(Duration.ofSeconds(31));
        var current = conversations.begin(id, owner);
        expect(() -> conversations.complete(stale, State.empty()), "CONVERSATION_BUSY");
        conversations.abandon(stale);
        conversations.complete(current, State.empty());
        Instant expires = null;
        for (int i = 0; i < 8; i++) {
            clock.advance(Duration.ofHours(20));
            expires = conversations.complete(conversations.begin(id, owner), State.empty());
        }
        assertThat(expires).isEqualTo(hard);
        var late = conversations.begin(id, owner);
        clock.at = hard;
        expect(() -> conversations.complete(late, State.empty()), "CONVERSATION_EXPIRED");
    }

    private long seed(String status) {
        long user = db.sql("INSERT INTO app_user(email,password_hash,role,status,email_verified) VALUES (?, '', 'BRAND', 'ACTIVE', true) RETURNING id")
                .param(UUID.randomUUID() + "@phase1-test.invalid").query(Long.class).single();
        db.sql("INSERT INTO brand_profile(user_id,company_name,status) VALUES (?, 'phase1-test', ?)").params(user, status).update();
        return user;
    }

    private String create(long owner) {
        var turn = conversations.begin(null, owner);
        conversations.complete(turn, State.empty());
        return turn.id().toString();
    }

    private static void expect(Runnable action, String code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(code));
    }

    static class MutableClock extends Clock {
        volatile Instant at;
        @Override public Instant instant() { return at; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(at, zone); }
        void advance(Duration duration) { at = at.plus(duration); }
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Config {
        @Bean DataSource dataSource() {
            return new DriverManagerDataSource(System.getenv("SPRING_DATASOURCE_URL"),
                    System.getenv("SPRING_DATASOURCE_USERNAME"), System.getenv("SPRING_DATASOURCE_PASSWORD"));
        }
        @Bean DataSourceTransactionManager transactionManager(DataSource ds) { return new DataSourceTransactionManager(ds); }
        @Bean JdbcClient jdbcClient(DataSource ds) { return JdbcClient.create(ds); }
        @Bean MutableClock clock() { return new MutableClock(); }
        @Bean AiConversationService conversations(JdbcClient db, MutableClock clock) {
            return new AiConversationService(new AiConversationRepository(db), new ObjectMapper(), clock);
        }
    }
}
