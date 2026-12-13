package com.craftpilot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.craftpilot.ExternalWorkerFixture.Reply;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;

/**
 * S1-2: the {@code craftpilot.internal.*} switch and its secrets. Off by default; when off, tickets cannot use
 * {@code launch-research-lg} and nothing answers on {@code /internal}. When on, the worker secret and the run-token
 * key must be configured (no default values), at least 32 bytes, different from each other, and the management port
 * must bind a loopback address; otherwise the application refuses to start, without echoing the secrets.
 */
@Testcontainers
class ExternalWorkerConfigTest {
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String SECRET = "worker-secret-" + UUID.randomUUID() + UUID.randomUUID();
    private static final String TOKEN_KEY = "run-token-key-" + UUID.randomUUID() + UUID.randomUUID();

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
    void switchedOffByDefaultTicketsCannotUseTheLgWorkflowAndInternalIsNotServed() throws Exception {
        try (ConfigurableApplicationContext context = start(Map.of())) {
            context.getBean(MinioClient.class).makeBucket(MakeBucketArgs.builder().bucket("craftpilot-ew-config").build());
            int port = ((WebServerApplicationContext) context).getWebServer().getPort();
            TestRestTemplate rest = new TestRestTemplate();
            rest.setUriTemplateHandler(new org.springframework.web.util.DefaultUriBuilderFactory(
                    "http://127.0.0.1:" + port));
            ExternalWorkerFixture fixture = ExternalWorkerFixture.create(context.getBean(JdbcClient.class),
                    context.getBean(PasswordEncoder.class), rest);

            var rejected = fixture.createTicket("launch-research-lg");
            assertThat(rejected.getStatusCode().value()).isEqualTo(400);
            assertThat(rejected.getBody().path("code").asText()).isEqualTo("WORKFLOW_DISABLED");
            assertThat(fixture.createTicket("launch-research-r3").getStatusCode().is2xxSuccessful()).isTrue();

            Reply internal = ExternalWorkerFixture.call(port, "POST", "/internal/v1/runs:claim", SECRET, null,
                    Map.of("workerId", "lg-a"));
            assertThat(internal.status()).isEqualTo(404);
        }
    }

    @Test
    void switchedOnWithoutTheWorkerSecretRefusesToStart() {
        assertRefused(Map.of("craftpilot.internal.run-token-key", TOKEN_KEY), "worker-secret");
    }

    @Test
    void switchedOnWithoutTheRunTokenKeyRefusesToStart() {
        assertRefused(Map.of("craftpilot.internal.worker-secret", SECRET), "run-token-key");
    }

    @Test
    void switchedOnWithAShortSecretRefusesToStart() {
        assertRefused(Map.of("craftpilot.internal.worker-secret", "short-secret",
                "craftpilot.internal.run-token-key", TOKEN_KEY), "worker-secret");
        assertRefused(Map.of("craftpilot.internal.worker-secret", SECRET,
                "craftpilot.internal.run-token-key", "short-key"), "run-token-key");
    }

    @Test
    void switchedOnWithTheSameValueForBothSecretsRefusesToStart() {
        assertRefused(Map.of("craftpilot.internal.worker-secret", SECRET,
                "craftpilot.internal.run-token-key", SECRET), "must differ");
    }

    @Test
    void switchedOnWithANonLoopbackAddressRefusesToStart() {
        assertRefused(Map.of("craftpilot.internal.worker-secret", SECRET,
                "craftpilot.internal.run-token-key", TOKEN_KEY,
                "craftpilot.internal.address", "0.0.0.0"), "loopback");
    }

    @Test
    void switchedOnWithBothSecretsStarts() {
        try (ConfigurableApplicationContext context = start(Map.of("craftpilot.internal.enabled", "true",
                "craftpilot.internal.port", "0",
                "craftpilot.internal.worker-secret", SECRET,
                "craftpilot.internal.run-token-key", TOKEN_KEY))) {
            assertThat(context.isRunning()).isTrue();
        }
    }

    private void assertRefused(Map<String, String> internal, String expectedMessagePart) {
        Map<String, String> props = new LinkedHashMap<>(internal);
        props.put("craftpilot.internal.enabled", "true");
        props.put("craftpilot.internal.port", "0");
        // validation runs while the bean is created (before the management port is bound), so Spring wraps it
        assertThatThrownBy(() -> start(props).close())
                .satisfies(failure -> {
                    Throwable root = failure;
                    while (root.getCause() != null) {
                        root = root.getCause();
                    }
                    assertThat(root).isInstanceOf(IllegalStateException.class);
                    assertThat(root.getMessage()).contains("craftpilot.internal").contains(expectedMessagePart);
                    // never echo a configured secret, anywhere in the cause chain
                    for (Throwable t = failure; t != null; t = t.getCause()) {
                        for (String value : internal.values()) {
                            if (value.length() >= 10) {
                                assertThat(String.valueOf(t.getMessage())).doesNotContain(value);
                            }
                        }
                    }
                });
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
        props.put("CRAFTPILOT_MINIO_BUCKET", "craftpilot-ew-config");
        props.put("craftpilot.auth.dev-enabled", "true");
        props.put("craftpilot.openai.base-url", "http://127.0.0.1:9");
        props.put("craftpilot.openai.api-key", "test-key");
        props.put("craftpilot.chat.base-url", "http://127.0.0.1:9");
        props.put("craftpilot.chat.api-key", "test-chat-key");
        props.put("craftpilot.outbox.dispatch-enabled", "false");
        props.put("craftpilot.runtime.worker-enabled", "false");
        // U4-6 production default is agent-platform; these tests exercise the internal switch without a platform.
        props.put("craftpilot.runtime.default-research-workflow", "launch-research-r3");
        props.putAll(extra);
        // application.yml sets craftpilot.internal.* and craftpilot.auth.dev-enabled, and it outranks builder
        // "default properties"; command-line arguments outrank both
        String[] args = props.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue())
                .toArray(String[]::new);
        return new SpringApplicationBuilder(CraftPilotApplication.class)
                .profiles("dev")
                .run(args);
    }

    private static String jdbcUrl() {
        String url = POSTGRES.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "currentSchema=craftpilot_app,public";
    }
}
