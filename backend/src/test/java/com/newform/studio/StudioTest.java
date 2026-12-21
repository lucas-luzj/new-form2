package com.newform.studio;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"studio.model.url=", "studio.model.name=", "studio.model.key=", "DEEPSEEK_API_KEY=", "platform.enabled=false"})
class StudioTest {
    private static final String R2 = """
            {"pattern":"borrow-return@1","name":"样品借还","borrower":"客户","item":"灯具",
             "partialReturn":true,"purchase":true,"returnTo":"INSPECTION","freeDays":3,
             "dayUnit":"NATURAL","includeStart":false,"repeatRoute":"REVIEW","approver":"主管"}
            """;

    @LocalServerPort int port;
    @Autowired JsonMapper mapper;
    @Autowired BorrowStudio studio;

    private HttpResponse<String> post(String path, String body) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/studio/" + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void c02ThresholdChangesOnlyFourAndSevenDays() throws Exception {
        var response = post("preview", R2);
        assertThat(response.statusCode()).isEqualTo(200);
        var result = mapper.readValue(response.body(), BorrowStudio.Preview.class);
        assertThat(result.questions()).isEmpty();
        assertThat(result.cases()).containsExactly(
                new BorrowStudio.Comparison(true, 3, "直接办理", "直接办理"),
                new BorrowStudio.Comparison(true, 4, "直接办理", "主管审批"),
                new BorrowStudio.Comparison(true, 7, "直接办理", "主管审批"),
                new BorrowStudio.Comparison(true, 8, "主管审批", "主管审批"),
                new BorrowStudio.Comparison(false, 1, "主管审批", "主管审批"));
        var r1 = studio.preview(mapper.readTree(R2.replace("\"freeDays\":3", "\"freeDays\":7")));
        assertThat(r1.cases()).allMatch(row -> row.candidate().equals(row.baseline()));
    }

    @Test
    void c10MissingCalendarBlocksRehearsalButFalseAndZeroAreKnown() {
        var draft = mapper.readTree(R2).deepCopy();
        var incomplete = draft.asObject().putNull("dayUnit").putNull("includeStart");
        var blocked = studio.preview(incomplete);
        assertThat(blocked.questions()).extracting(BorrowStudio.Question::field)
                .containsExactlyInAnyOrder("dayUnit", "includeStart");
        assertThat(blocked.questions()).allMatch(q -> q.code().equals("E050"));
        assertThat(blocked.cases()).isEmpty();
        var completed = studio.preview(incomplete.put("dayUnit", "WORKING").put("includeStart", false)
                .put("freeDays", 0).put("purchase", false));
        assertThat(completed.summary()).contains("不含申请当天", "禁止转购", "工作日");
        assertThat(completed.spec().route(true, 1)).isEqualTo("主管审批");
    }

    @Test
    void subsequentRequestsCanReuseTheSameLimit() {
        var spec = studio.preview(mapper.readTree(R2.replace("REVIEW", "SAME_LIMIT"))).spec();
        assertThat(spec.route(false, 3)).isEqualTo("直接办理");
        assertThat(spec.route(false, 4)).isEqualTo("主管审批");
        assertThatThrownBy(() -> spec.route(true, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"freeDays\":-1", "\"freeDays\":366", "\"freeDays\":3.5", "\"freeDays\":\"3\"",
            "\"freeDays\":3,\"cases\":[]", "\"freeDays\":3,\"freeDays\":4", "\"freeDays\":3,\"sql\":\"ignored\""})
    void rejectsInvalidRulesOrInjectedExpectations(String replacement) throws Exception {
        assertThat(post("preview", R2.replace("\"freeDays\":3", replacement)).statusCode()).isEqualTo(400);
    }

    @Test
    void unavailableModelNeverReturnsAnExample() throws Exception {
        assertThat(post("generate", "{\"text\":\" \"}").statusCode()).isEqualTo(400);
        assertThat(post("generate", "{\"text\":\"借样\"}").statusCode()).isEqualTo(503);
    }

    @Test
    void deepSeekChecksJsonBeforeSwitchingAndKeepsKeysOutOfStatusAndLegacyLab() throws Exception {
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
            var model = new ModelDrafts(studio, mapper, "", "", "", "", "", gateway);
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
            assertThat(model.configured()).isFalse();
            assertThatThrownBy(() -> model.generate("测试")).isInstanceOf(ResponseStatusException.class);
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
            var fromEnv = new ModelDrafts(studio, mapper, "", "", "", token, "", gateway);
            assertThat(fromEnv.status().name()).isEqualTo("deepseek-flash");
            content.set("{\"ok\":true}");
            assertThat(fromEnv.test().configured()).isTrue();
            assertThat(fromEnv.configured()).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void modelProposalsUseTheSameContractAndCannotOverrideCases() throws Exception {
        var output = new AtomicReference<>(R2.replace("\"NATURAL\"", "null"));
        var requestBody = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            try (exchange) {
                requestBody.set(mapper.readTree(exchange.getRequestBody()).path("messages").path(1).path("content").asString());
                byte[] body = mapper.writeValueAsBytes(Map.of("choices", List.of(Map.of("message", Map.of("content", output.get())))));
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var model = new ModelDrafts(studio, mapper,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions", "local", "", "", "");
            var result = model.generate("延期超过 3 天要主管批。");
            assertThat(requestBody.get()).isEqualTo("延期超过 3 天要主管批。");
            assertThat(result.questions()).extracting(BorrowStudio.Question::field).containsExactly("dayUnit");
            output.set("{\"unsupported\":true}");
            assertThatThrownBy(() -> model.generate("区分 VIP"))
                    .isInstanceOfSatisfying(ResponseStatusException.class,
                            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
            output.set(R2.replace("{", "{\"cases\":[],"));
            assertThatThrownBy(() -> model.generate("借样"))
                    .isInstanceOfSatisfying(ResponseStatusException.class,
                            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
        } finally {
            server.stop(0);
        }
    }
}
