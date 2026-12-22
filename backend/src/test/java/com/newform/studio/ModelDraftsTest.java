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
                payload.set(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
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
            var model = new ModelDrafts(mapper, "", "", gateway);
            assertThat(model.status().configured()).isFalse();
            var settings = mapper.readValue(mapper.writeValueAsString(Map.of("name", "deepseek-flash", "key", token)),
                    ModelDrafts.Settings.class);
            assertThat(mapper.writeValueAsString(settings)).doesNotContain(token);
            var status = model.activate(settings);
            assertThat(status.temporary()).isTrue();
            assertThat(mapper.writeValueAsString(status)).doesNotContain(token);
            assertThat(authorization.get()).isEqualTo("Bearer " + token);
            assertThat(payload.get()).doesNotContain(token);
            var body = mapper.readTree(payload.get());
            assertThat(body.path("model").asString()).isEqualTo("deepseek-flash");
            assertThat(body.path("response_format").path("type").asString()).isEqualTo("json_object");
            assertThat(body.path("thinking").path("type").asString()).isEqualTo("disabled");
            assertThat(body.path("messages").path(1).path("content").asString()).isEqualTo("测试连接");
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
            assertThat(fromEnv.status().temporary()).isFalse();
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
}
