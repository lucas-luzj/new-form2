package com.newform.studio;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class ModelDrafts {
    private static final URI DEEPSEEK = URI.create("https://api.deepseek.com/chat/completions");
    private static final String FLASH = "deepseek-flash";
    public record Status(String provider, String name, boolean configured, boolean temporary) {}
    public record Settings(String name, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String key) {
        @Override public String toString() { return "Settings[redacted]"; }
    }
    private record Connection(URI endpoint, String name, String key) {
        boolean ready() {
            return endpoint.isAbsolute() && !name.isBlank() && !key.isBlank();
        }

        @Override public String toString() { return "Connection[redacted]"; }
    }

    private final HttpClient client;
    private final JsonMapper mapper;
    private final Connection startup;
    private volatile Connection active;

    @Autowired
    ModelDrafts(JsonMapper mapper, @Value("${DEEPSEEK_API_KEY:}") String deepSeekKey,
                @Value("${DEEPSEEK_MODEL:}") String deepSeekModel) {
        this(mapper, deepSeekKey, deepSeekModel,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
    }

    ModelDrafts(JsonMapper mapper, String deepSeekKey, String deepSeekModel, HttpClient client) {
        this.client = client;
        this.mapper = mapper;
        startup = new Connection(DEEPSEEK, deepSeekModel.isBlank() ? FLASH : deepSeekModel, deepSeekKey.strip());
        active = startup;
    }

    public Status status() {
        return status(active);
    }

    private Status status(Connection connection) {
        return new Status(DEEPSEEK.equals(connection.endpoint) ? "DeepSeek" : "Chat Completions",
                connection.name, connection.ready(), connection != startup);
    }

    public Status restore() {
        active = startup;
        return status(startup);
    }

    public Status test() {
        var current = active;
        check(current);
        return status(current);
    }

    public Status activate(Settings settings) {
        if (settings.name == null || !settings.name.matches("[a-zA-Z0-9._-]{1,100}")) {
            throw new IllegalArgumentException("请填写有效的 DeepSeek 模型名称");
        }
        if (settings.key == null || !settings.key.matches("[!-~]{1,512}")) {
            throw new IllegalArgumentException("请填写 DeepSeek API Key，不能包含空格或换行");
        }
        var next = new Connection(DEEPSEEK, settings.name, settings.key);
        check(next);
        active = next;
        return status(next);
    }

    private void check(Connection connection) {
        var result = request(connection, "连接测试。只返回一个 JSON 对象，格式为 {\"ok\":true}。", "测试连接", 64);
        if (!result.path("ok").isBoolean() || !result.path("ok").booleanValue()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型已响应，但未通过 JSON 格式测试。");
        }
    }

    public JsonNode propose(String instruction, String text) {
        return request(active, instruction, text, 8192);
    }

    private JsonNode request(Connection connection, String instruction, String text, int maxTokens) {
        if (!connection.ready()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "尚未配置模型，请使用样例或手动编辑。");
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("model", connection.name);
        body.put("response_format", Map.of("type", "json_object"));
        body.put("messages", List.of(Map.of("role", "system", "content", instruction),
                Map.of("role", "user", "content", text)));
        if (DEEPSEEK.equals(connection.endpoint)) {
            body.put("thinking", Map.of("type", "disabled"));
            body.put("max_tokens", maxTokens);
            body.put("stream", false);
        }
        var request = HttpRequest.newBuilder(connection.endpoint).timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        if (!connection.key.isBlank()) {
            if (!connection.key.matches("[!-~]+")) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "服务端模型密钥格式无效，请检查配置。");
            }
            request.header("Authorization", "Bearer " + connection.key);
        }
        try {
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                String reason = switch (response.statusCode()) {
                    case 400, 422 -> "请检查模型名称、接口和请求参数";
                    case 401, 403 -> "请检查 API Key 和模型访问权限";
                    case 402 -> "请检查模型账户余额";
                    case 429 -> "请求过于频繁，请稍后再试";
                    default -> "请检查模型服务是否可用";
                };
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型请求失败（" + response.statusCode() + "）：" + reason);
            }
            JsonNode choice = mapper.readTree(response.body()).path("choices").path(0);
            if ("length".equals(choice.path("finish_reason").asString(""))) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型输出超出长度限制，请拆分需求后再试。");
            }
            JsonNode content = choice.path("message").path("content");
            if (!content.isString() || content.asString().isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型返回空内容，请调整描述或检查模型设置。");
            }
            JsonNode draft = mapper.readTree(content.asString());
            if (!draft.isObject()) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型未返回 JSON 对象。");
            if (draft.path("unsupported").isBoolean() && draft.path("unsupported").booleanValue()) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "当前定义无法表达这段需求，请调整规则范围。");
            }
            return draft;
        } catch (JacksonException | IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型输出不是有效的 JSON。");
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型连接失败或超时，请检查模型配置。");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "模型请求已中断。");
        }
    }
}
