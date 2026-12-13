package com.craftpilot;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.util.LinkedMultiValueMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Shared set-up for the external-worker tests (S1-2): one merchant with a survey on one revision, tickets created
 * through the public API with a chosen workflow, and a plain HTTP client for the management port.
 */
final class ExternalWorkerFixture {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String PASSWORD = UUID.randomUUID().toString();
    static final String OWNER = "ew-owner";
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    final TestRestTemplate rest;
    final UUID merchant;
    final UUID revision;
    final UUID surveyId;
    final UUID group;
    private boolean authorReady;

    private ExternalWorkerFixture(TestRestTemplate rest, UUID merchant, UUID revision, UUID surveyId, UUID group) {
        this.rest = rest;
        this.merchant = merchant;
        this.revision = revision;
        this.surveyId = surveyId;
        this.group = group;
    }

    static ExternalWorkerFixture create(JdbcClient jdbc, PasswordEncoder encoder, TestRestTemplate rest) {
        UUID merchant = UUID.randomUUID();
        jdbc.sql("INSERT INTO merchant(id,name) VALUES (:id,'External Worker Merchant')").param("id", merchant).update();
        UUID owner = UUID.randomUUID();
        jdbc.sql("INSERT INTO principal(id,login,display_name) VALUES (:id,:login,:login)")
                .param("id", owner).param("login", OWNER).update();
        jdbc.sql("""
                INSERT INTO dev_credential(principal_id,password_hash,created_at,expires_at)
                VALUES (:p,:h,clock_timestamp()-interval '1 day', clock_timestamp()+interval '1 day')
                """).param("p", owner).param("h", encoder.encode(PASSWORD)).update();
        jdbc.sql("INSERT INTO merchant_member(merchant_id,principal_id,role_code) VALUES (:m,:p,'OWNER')")
                .param("m", merchant).param("p", owner).update();
        UUID group = id(post(rest, "/merchants/" + merchant + "/groups", Map.of("name", "EwRoom")));
        UUID campaign = id(post(rest, "/merchants/" + merchant + "/campaigns", Map.of("name", "EwCamp")));
        UUID style = id(post(rest, "/merchants/" + merchant + "/campaigns/" + campaign + "/styles",
                Map.of("name", "Pouch", "category", "bag")));
        UUID asset = uploadAsset(rest, merchant);
        UUID revision = id(post(rest, "/merchants/" + merchant + "/styles/" + style + "/revisions", Map.of(
                "assetIds", List.of(asset),
                "bomItems", List.of(Map.of("lineNo", 1, "materialCode", "LIN-1", "materialName", "Linen",
                        "quantity", 1, "unit", "pc", "costGap", false)),
                "notes", "v1")));
        UUID survey = id(post(rest, "/merchants/" + merchant + "/groups/" + group + "/surveys",
                Map.of("revisionIds", List.of(revision))));
        return new ExternalWorkerFixture(rest, merchant, revision, survey, group);
    }

    static final String AUTHOR = "ew-author";

    /**
     * Posts a group message about the fixture revision as a group admin and returns the opinion evidence it
     * produced (needs an embeddings stub at craftpilot.openai.base-url).
     */
    UUID evidence(JdbcClient jdbc, PasswordEncoder encoder, String text) {
        if (!authorReady) {
            UUID author = UUID.randomUUID();
            jdbc.sql("INSERT INTO principal(id,login,display_name) VALUES (:id,:login,:login)")
                    .param("id", author).param("login", AUTHOR).update();
            jdbc.sql("""
                    INSERT INTO dev_credential(principal_id,password_hash,created_at,expires_at)
                    VALUES (:p,:h,clock_timestamp()-interval '1 day', clock_timestamp()+interval '1 day')
                    """).param("p", author).param("h", encoder.encode(PASSWORD)).update();
            jdbc.sql("INSERT INTO merchant_member(merchant_id,principal_id,role_code) VALUES (:m,:p,'MEMBER')")
                    .param("m", merchant).param("p", author).update();
            var put = rest.exchange("/api/v1/merchants/" + merchant + "/groups/" + group + "/members/" + author,
                    HttpMethod.PUT, new HttpEntity<>(Map.of("role", "ADMIN", "enabled", true), headers()),
                    JsonNode.class);
            assertThat(put.getStatusCode().is2xxSuccessful()).as("add author -> %s", put.getBody()).isTrue();
            authorReady = true;
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth(AUTHOR, PASSWORD);
        headers.setContentType(MediaType.APPLICATION_JSON);
        var posted = rest.exchange("/api/v1/merchants/" + merchant + "/groups/" + group + "/messages",
                HttpMethod.POST, new HttpEntity<>(Map.of("clientMsgId", UUID.randomUUID(), "text", text,
                        "card", Map.of("revisionId", revision)), headers), JsonNode.class);
        assertThat(posted.getStatusCode().is2xxSuccessful()).as("message -> %s", posted.getBody()).isTrue();
        UUID messageId = id(posted.getBody());
        return jdbc.sql("""
                SELECT e.id FROM evidence_ref e
                JOIN feedback_opinion o ON o.merchant_id = e.merchant_id AND o.id = e.source_id
                WHERE e.merchant_id = :m AND e.survey_id = :s AND e.source_type = 'FEEDBACK_OPINION'
                  AND o.message_id = :msg
                ORDER BY e.seq LIMIT 1
                """).param("m", merchant).param("s", surveyId).param("msg", messageId).query(UUID.class).single();
    }

    /** Creates a ticket with {@code workflowId} through the public API; returns the raw response.
     * {@code null} omits the field so the server default research workflow applies (U4-6). */
    ResponseEntity<JsonNode> createTicket(String workflowId) {
        HttpHeaders headers = headers();
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("revisionIds", List.of(revision));
        body.put("objective", "Decide whether to produce");
        if (workflowId != null) {
            body.put("workflowId", workflowId);
        }
        return rest.exchange("/api/v1/merchants/" + merchant + "/surveys/" + surveyId + "/tickets",
                HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }

    /** Creates a ticket and returns its run id. */
    UUID createRun(String workflowId) {
        ResponseEntity<JsonNode> created = createTicket(workflowId);
        assertThat(created.getStatusCode().is2xxSuccessful()).as("create ticket -> %s", created.getBody()).isTrue();
        return UUID.fromString(created.getBody().path("runId").asText());
    }

    /** Cancels a run through the public API (as the merchant would). */
    void cancelRun(UUID runId) {
        String base = "/api/v1/merchants/" + merchant + "/runtime/runs/" + runId;
        JsonNode run = rest.exchange(base, HttpMethod.GET, new HttpEntity<>(headers()), JsonNode.class).getBody();
        var response = rest.exchange(base + "/cancel", HttpMethod.POST, new HttpEntity<>(Map.of(
                "expectedVersion", run.path("version").asLong(), "reason", "merchant cancelled"), headers()),
                JsonNode.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).as("cancel -> %s", response.getBody()).isTrue();
    }

    record Reply(int status, JsonNode body, java.net.http.HttpHeaders headers) {
        String code() {
            return body == null ? null : body.path("code").asText(null);
        }

        String header(String name) {
            return headers == null ? null : headers.firstValue(name).orElse(null);
        }
    }

    /** Plain HTTP call to {@code port} (the management port or the main port). */
    static Reply call(int port, String method, String path, String bearer, String runToken, Object body) {
        return call(port, method, path, bearer, runToken, body, Map.of(), null);
    }

    /**
     * Plain HTTP call with extra headers; {@code timeout} (nullable) makes the client give up and disconnect, which
     * surfaces as {@link java.net.http.HttpTimeoutException} wrapped in an IllegalStateException.
     */
    static Reply call(int port, String method, String path, String bearer, String runToken, Object body,
                      Map<String, String> extraHeaders, java.time.Duration timeout) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("Content-Type", "application/json")
                    .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(body instanceof String text ? text
                                    : JSON.writeValueAsString(body)));
            if (bearer != null) {
                request.header("Authorization", "Bearer " + bearer);
            }
            if (runToken != null) {
                request.header("X-Run-Token", runToken);
            }
            extraHeaders.forEach(request::header);
            if (timeout != null) {
                request.timeout(timeout);
            }
            HttpResponse<String> response = HTTP.send(request.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            String text = response.body();
            return new Reply(response.statusCode(), text == null || text.isBlank() ? null : JSON.readTree(text),
                    response.headers());
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    private static JsonNode post(TestRestTemplate rest, String path, Object body) {
        var response = rest.exchange("/api/v1" + path, HttpMethod.POST, new HttpEntity<>(body, headers()),
                JsonNode.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).as("POST %s -> %s", path, response.getBody()).isTrue();
        return response.getBody();
    }

    static HttpHeaders headers() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth(OWNER, PASSWORD);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private static UUID id(JsonNode body) {
        return UUID.fromString(body.path("id").asText());
    }

    private static UUID uploadAsset(TestRestTemplate rest, UUID merchant) {
        var body = new LinkedMultiValueMap<String, Object>();
        body.add("kind", "image");
        body.add("file", new ByteArrayResource(("ew-img-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)) {
            @Override
            public String getFilename() {
                return "ew.png";
            }
        });
        HttpHeaders headers = headers();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        var resp = rest.exchange("/api/v1/merchants/" + merchant + "/assets", HttpMethod.POST,
                new HttpEntity<>(body, headers), JsonNode.class);
        return UUID.fromString(resp.getBody().path("id").asText());
    }
}
