package com.craftpilot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * U4-6: production default is {@code agent-platform}; misconfiguration must refuse to start (no silent Java fallback).
 */
@Testcontainers
class ResearchWorkflowDefaultsTest {
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String SECRET = "worker-secret-" + UUID.randomUUID() + UUID.randomUUID();
    private static final String TOKEN_KEY = "run-token-key-" + UUID.randomUUID() + UUID.randomUUID();
    private static final String PLATFORM_SECRET = "agent-api-secret-" + UUID.randomUUID() + UUID.randomUUID();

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
    void platformDefaultWithoutInternalOrSecretRefusesToStart() {
        assertThatThrownBy(() -> start(Map.of(
                "craftpilot.runtime.default-research-workflow", "agent-platform",
                "craftpilot.internal.enabled", "false")).close())
                .satisfies(failure -> {
                    Throwable root = failure;
                    while (root.getCause() != null) {
                        root = root.getCause();
                    }
                    assertThat(root).isInstanceOf(IllegalStateException.class);
                    assertThat(root.getMessage()).contains("agent-platform")
                            .contains("Refusing to start rather than falling back to Java");
                });
    }

    @Test
    void platformDefaultStartsWhenInternalAndSecretAreConfigured() {
        try (ConfigurableApplicationContext context = start(Map.of(
                "craftpilot.runtime.default-research-workflow", "agent-platform",
                "craftpilot.internal.enabled", "true",
                "craftpilot.internal.port", "0",
                "craftpilot.internal.worker-secret", SECRET,
                "craftpilot.internal.run-token-key", TOKEN_KEY,
                "craftpilot.agent-platform.secret", PLATFORM_SECRET))) {
            assertThat(context.isRunning()).isTrue();
        }
    }

    @Test
    void javaDefaultStartsWithoutPlatformSecrets() {
        try (ConfigurableApplicationContext context = start(Map.of(
                "craftpilot.runtime.default-research-workflow", "launch-research-r3",
                "craftpilot.internal.enabled", "false"))) {
            assertThat(context.isRunning()).isTrue();
        }
    }

    private static ConfigurableApplicationContext start(Map<String, String> extra) {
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
        props.put("CRAFTPILOT_MINIO_BUCKET", "craftpilot-u4-default-wf");
        props.put("craftpilot.auth.dev-enabled", "true");
        props.put("craftpilot.openai.base-url", "http://127.0.0.1:9");
        props.put("craftpilot.openai.api-key", "test-key");
        props.put("craftpilot.chat.base-url", "http://127.0.0.1:9");
        props.put("craftpilot.chat.api-key", "test-chat-key");
        props.put("craftpilot.outbox.dispatch-enabled", "false");
        props.put("craftpilot.runtime.worker-enabled", "false");
        props.putAll(extra);
        String[] args = props.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue())
                .toArray(String[]::new);
        return new SpringApplicationBuilder(CraftPilotApplication.class).profiles("dev").run(args);
    }

    private static String jdbcUrl() {
        String url = POSTGRES.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "currentSchema=craftpilot_app,public";
    }
}
