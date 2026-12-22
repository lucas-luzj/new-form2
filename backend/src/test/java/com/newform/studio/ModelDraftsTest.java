package com.newform.studio;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ModelDraftsTest {
    private final JsonMapper mapper = new JsonMapper();

    @Test
    void deepSeekChecksJsonBeforeSwitchingAndKeepsKeysOutOfStatus() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var token = UUID.randomUUID().toString();
        var authorization = new AtomicReference<String>();
        var payload = new AtomicReference<String>();
        var content = new AtomicReference<>("{\"ok\":true}");
        var code = new AtomicInteger(200);
        server.createContext("/chat/completions", exchange -> {
            try (exchange) {
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                payload.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                var response = mapper.writeValueAsBytes(Map.of("choices", List.of(Map.of("message", Map.of("content", content.get())))));
                exchange.sendResponseHeaders(code.get(), response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try (var local = HttpClient.newHttpClient()) {
            var gateway = mock(HttpClient.class);
            when(gateway.send(any(HttpRequest.class), any())).thenAnswer(call -> {
                HttpRequest original = call.getArgument(0);
                assertThat(original.uri()).isEqualTo(URI.create("https://api.deepseek.com/chat/completions"));
                var redirected = HttpRequest.newBuilder(original, (k, v) -> true)
                        .uri(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions")).build();
                return local.send(redirected, HttpResponse.BodyHandlers.ofString());
            });
            var store = new MemorySettingsStore();
            var model = new ModelDrafts(mapper, "", "", gateway, store);
            assertThat(model.status().configured()).isFalse();
            var settings = mapper.readValue(mapper.writeValueAsString(Map.of("name", "deepseek-flash", "key", token)),
                    ModelDrafts.Settings.class);
            assertThat(mapper.writeValueAsString(settings)).doesNotContain(token);
            var status = model.activate(settings);
            assertThat(status.persisted()).isTrue();
            assertThat(status.temporary()).isFalse();
            assertThat(mapper.writeValueAsString(status)).doesNotContain(token);
            assertThat(authorization.get()).isEqualTo("Bearer " + token);
            assertThat(payload.get()).doesNotContain(token);
            var body = mapper.readTree(payload.get());
            assertThat(body.path("model").asString()).isEqualTo("deepseek-flash");
            assertThat(body.path("response_format").path("type").asString()).isEqualTo("json_object");
            assertThat(body.path("thinking").path("type").asString()).isEqualTo("disabled");
            assertThat(body.path("messages").path(1).path("content").asString()).isEqualTo("测试连接");
            assertThat(store.get(ModelDrafts.ENDPOINT_KEY)).isEqualTo("https://api.deepseek.com/chat/completions");
            assertThat(store.get(ModelDrafts.MODEL_KEY)).isEqualTo("deepseek-flash");
            assertThat(store.get(ModelDrafts.API_KEY)).isEqualTo(token);
            var replacement = new ModelDrafts.Settings("other-model", UUID.randomUUID().toString());
            for (var invalid : List.of(" ", "{}", "{\"ok\":\"true\"}", "[]")) {
                content.set(invalid);
                assertThatThrownBy(() -> model.activate(replacement)).isInstanceOf(ResponseStatusException.class);
                assertThat(model.status()).isEqualTo(status);
            }
            code.set(401);
            content.set(token);
            assertThatThrownBy(() -> model.activate(replacement)).hasMessageContaining("401").hasMessageNotContaining(token);
            code.set(200);
            content.set("{\"name\":\"设备管理\"}");
            assertThat(model.propose("JSON", "设备登记").path("name").asString()).isEqualTo("设备管理");
            assertThat(authorization.get()).isEqualTo("Bearer " + token);
            assertThat(model.restore().configured()).isFalse();
            var fromEnv = new ModelDrafts(mapper, token, "", gateway);
            assertThat(fromEnv.status().name()).isEqualTo("deepseek-flash");
            content.set("{\"ok\":true}");
            assertThat(fromEnv.test().configured()).isTrue();
            assertThat(fromEnv.status().persisted()).isFalse();
            assertThat(fromEnv.status().temporary()).isTrue();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void conversationStreamsReasoningAndContent() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var payload = new AtomicReference<String>();
        var events = List.of(
                Map.of("choices", List.of(Map.of("delta", Map.of("reasoning_content", "先看需求")))),
                Map.of("choices", List.of(Map.of("delta", Map.of("content", "{\"reply\":")))),
                Map.of("choices", List.of(Map.of("delta", Map.of("content", "\"好\"}"), "finish_reason", "stop"))));
        server.createContext("/", exchange -> {
            try (exchange) {
                payload.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                for (var event : events) {
                    exchange.getResponseBody().write(("data: " + mapper.writeValueAsString(event) + "\n\n")
                            .getBytes(StandardCharsets.UTF_8));
                }
                exchange.getResponseBody().write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        try (var client = HttpClient.newHttpClient()) {
            var endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions";
            var store = new MemorySettingsStore();
            store.put(ModelDrafts.ENDPOINT_KEY, endpoint, null);
            var model = new ModelDrafts(mapper, "", "", client, store);
            var deltas = new java.util.ArrayList<ModelDrafts.Delta>();
            var completion = model.converse(List.of(new ModelDrafts.Turn("user", "你好")), true, deltas::add);
            assertThat(completion.truncated()).isFalse();
            assertThat(ModelDrafts.object(mapper, completion.content()).path("reply").asString()).isEqualTo("好");
            assertThat(deltas).contains(new ModelDrafts.Delta(true, "先看需求"));
            assertThat(mapper.readTree(payload.get()).path("stream").asBoolean()).isTrue();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void unconfiguredModelRejectsProposal() {
        var model = new ModelDrafts(mapper, "", "", mock(HttpClient.class));
        assertThatThrownBy(() -> model.propose("JSON", "设备登记"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(503));
    }

    @Test
    void savedConfigSurvivesRestartAndSupportsCustomEndpoint() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var authRef = new AtomicReference<String>();
        var modelRef = new AtomicReference<String>();
        server.createContext("/", exchange -> {
            try (exchange) {
                authRef.set(exchange.getRequestHeaders().getFirst("Authorization"));
                var body = mapper.readTree(exchange.getRequestBody().readAllBytes());
                modelRef.set(body.path("model").asString());
                var response = mapper.writeValueAsBytes(Map.of("choices",
                        List.of(Map.of("message", Map.of("content", "{\"ok\":true}")))));
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            var endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions";
            var store = new MemorySettingsStore();
            var first = new ModelDrafts(mapper, "", "", HttpClient.newHttpClient(), store);
            var status = first.activate(UUID.randomUUID(), new ModelDrafts.Settings("my-model", "sk-test", endpoint));
            assertThat(status.endpoint()).isEqualTo(endpoint);
            assertThat(status.name()).isEqualTo("my-model");
            assertThat(status.configured()).isTrue();
            assertThat(status.persisted()).isTrue();
            assertThat(store.get(ModelDrafts.API_KEY)).isEqualTo("sk-test");
            assertThat(authRef.get()).isEqualTo("Bearer sk-test");
            assertThat(modelRef.get()).isEqualTo("my-model");

            var restarted = new ModelDrafts(mapper, "", "", HttpClient.newHttpClient(), store);
            var loaded = restarted.status();
            assertThat(loaded.configured()).isTrue();
            assertThat(loaded.persisted()).isTrue();
            assertThat(loaded.endpoint()).isEqualTo(endpoint);
            assertThat(loaded.name()).isEqualTo("my-model");
            assertThat(restarted.propose("JSON", "设备登记").path("ok").booleanValue()).isTrue();

            var updated = restarted.activate(UUID.randomUUID(), new ModelDrafts.Settings("my-model", "", endpoint));
            assertThat(updated.configured()).isTrue();
            assertThat(store.get(ModelDrafts.API_KEY)).isEqualTo("sk-test");

            var cleared = restarted.restore();
            assertThat(cleared.persisted()).isFalse();
            assertThat(cleared.configured()).isFalse();
            assertThat(cleared.name()).isEqualTo("deepseek-flash");
            assertThat(store.list()).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void remoteEndpointRequiresKeyAndModelNameIsValidated() {
        var model = new ModelDrafts(mapper, "", "", mock(HttpClient.class));
        assertThatThrownBy(() -> model.activate(new ModelDrafts.Settings("remote", "", "https://example.com/v1/chat/completions")))
                .hasMessageContaining("请填写 API Key");
        assertThatThrownBy(() -> model.activate(new ModelDrafts.Settings("bad name", "sk-x", null)))
                .hasMessageContaining("请填写有效的模型名称");
    }
}
