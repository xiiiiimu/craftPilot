package com.craftpilot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * S0-3: {@code craftpilot.runtime.final-consistency-check} may only be turned on together with a research prompt
 * that outputs {@code pollReadings} and {@code concerns} (4, 4.1, 4.2). With any other prompt, including the
 * default v2, the application refuses to start instead of failing every run that saw a poll.
 */
@Testcontainers
class FinalConsistencyStartupTest {
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg16-trixie@sha256:9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a")
                    .asCompatibleSubstituteFor("postgres"));
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(
            "redis:7.4.12-alpine3.22@sha256:7f7d30b7fdd09467bac58198a1f166dd69789d348d4fe859cccb20e0cf287fbe")
            .withExposedPorts(6379);
    @Container
    static final GenericContainer<?> MINIO = new GenericContainer<>(
            "cgr.dev/chainguard/minio@sha256:786cb11d340b1a657de8dc899560e36e1d1fb371d3d6f3eb6c903a0bb0cec714")
            .withEnv("MINIO_ROOT_USER", MINIO_USER).withEnv("MINIO_ROOT_PASSWORD", MINIO_PASSWORD)
            .withCommand("server", "/data").withExposedPorts(9000)
            .waitingFor(Wait.forHttp("/minio/health/ready").forStatusCode(200));

    @Test
    void defaultPromptV2WithTheCheckOnRefusesToStart() {
        assertThatThrownBy(() -> start(true, null).close())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("final-consistency-check")
                .hasMessageContaining("research-agent-r3 version 2 does not");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "3a", "3b", "3c"})
    void pinnedPromptWithoutTheFieldsRefusesToStart(String version) {
        assertThatThrownBy(() -> start(true, version).close())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("research-agent-r3 version " + version + " does not");
    }

    @ParameterizedTest
    @ValueSource(strings = {"4", "4.1", "4.2"})
    void pinnedPromptWithTheFieldsStarts(String version) {
        try (ConfigurableApplicationContext context = start(true, version)) {
            assertThat(context.isRunning()).isTrue();
        }
    }

    @Test
    void defaultPromptWithTheCheckOffStarts() {
        try (ConfigurableApplicationContext context = start(false, null)) {
            assertThat(context.isRunning()).isTrue();
        }
    }

    private static ConfigurableApplicationContext start(boolean check, String promptVersion) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("server.port", "0");
        props.put("CRAFTPILOT_JDBC_URL", jdbcUrl());
        props.put("CRAFTPILOT_POSTGRES_USER", POSTGRES.getUsername());
        props.put("CRAFTPILOT_POSTGRES_PASSWORD", POSTGRES.getPassword());
        props.put("CRAFTPILOT_REDIS_HOST", REDIS.getHost());
        props.put("CRAFTPILOT_REDIS_PORT", REDIS.getMappedPort(6379).toString());
        props.put("CRAFTPILOT_MINIO_ENDPOINT", "http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000));
        props.put("CRAFTPILOT_MINIO_ACCESS_KEY", MINIO_USER);
        props.put("CRAFTPILOT_MINIO_SECRET_KEY", MINIO_PASSWORD);
        props.put("CRAFTPILOT_MINIO_BUCKET", "craftpilot-startup-check");
        props.put("craftpilot.auth.dev-enabled", "true");
        props.put("craftpilot.openai.base-url", "http://127.0.0.1:9");
        props.put("craftpilot.openai.api-key", "test-key");
        props.put("craftpilot.chat.base-url", "http://127.0.0.1:9");
        props.put("craftpilot.chat.api-key", "test-chat-key");
        props.put("craftpilot.outbox.dispatch-enabled", "false");
        props.put("craftpilot.runtime.worker-enabled", "false");
        props.put("craftpilot.runtime.final-consistency-check", Boolean.toString(check));
        props.put("craftpilot.runtime.research-prompt-version", promptVersion == null ? "" : promptVersion);
        return new SpringApplicationBuilder(CraftPilotApplication.class)
                .profiles("dev")
                .properties(props)
                .run();
    }

    private static String jdbcUrl() {
        String url = POSTGRES.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "currentSchema=craftpilot_app,public";
    }
}
