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

import javax.sql.DataSource;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

@Service
public class ModelDrafts {
    private static final URI DEEPSEEK = URI.create("https://api.deepseek.com/chat/completions");
    private static final String FLASH = "deepseek-flash";
    private static final List<String> LOCAL_HOSTS = List.of("127.0.0.1", "localhost", "[::1]");
    private static final Duration STREAM_LIMIT = Duration.ofMinutes(6);
    public static final String ENDPOINT_KEY = "model.endpoint";
    public static final String MODEL_KEY = "model.name";
    public static final String API_KEY = "model.api_key";

    public record Status(String endpoint, String name, boolean configured, boolean temporary, boolean persisted,
                         String message) {}

    public record Settings(String name, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String key,
                           String endpoint) {
        public Settings(String name, String key) {
            this(name, key, null);
        }

        @Override public String toString() { return "Settings[redacted]"; }
    }

    private record Connection(URI endpoint, String name, String key) {
        boolean local() {
            return endpoint.getHost() != null && LOCAL_HOSTS.contains(endpoint.getHost());
        }

        boolean ready() {
            return endpoint.isAbsolute() && !name.isBlank() && (!key.isBlank() || local());
        }

        @Override public String toString() { return "Connection[redacted]"; }
    }

    private final HttpClient client;
    private final JsonMapper mapper;
    private final SettingsStore store;
    private final Connection startup;

    @Autowired
    ModelDrafts(JsonMapper mapper, DataSource dataSource,
                @Value("${DEEPSEEK_API_KEY:}") String deepSeekKey,
                @Value("${DEEPSEEK_MODEL:}") String deepSeekModel) {
        this(mapper, deepSeekKey, deepSeekModel,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                SettingsStore.open(dataSource));
    }

    ModelDrafts(JsonMapper mapper, String deepSeekKey, String deepSeekModel, HttpClient client) {
        this(mapper, deepSeekKey, deepSeekModel, client, new MemorySettingsStore());
    }

    ModelDrafts(JsonMapper mapper, String deepSeekKey, String deepSeekModel, HttpClient client, SettingsStore store) {
        this.client = client;
        this.mapper = mapper;
        this.store = store;
        startup = new Connection(DEEPSEEK, deepSeekModel.isBlank() ? FLASH : deepSeekModel, deepSeekKey.strip());
    }

    private Map<String, String> stored() {
        var result = new LinkedHashMap<String, String>();
        for (var entry : store.list()) {
            if (entry.key().startsWith("model.")) result.put(entry.key(), entry.value());
        }
        return result;
    }

    private static Connection connection(String endpointText, String name, String key) {
        URI endpoint;
        try {
            endpoint = URI.create(endpointText == null ? "" : endpointText.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("请填写有效的模型接口地址");
        }
        var scheme = endpoint.getScheme();
        var host = endpoint.getHost();
        boolean localHttp = "http".equals(scheme) && host != null && LOCAL_HOSTS.contains(host);
        if (host == null || !("https".equals(scheme) || localHttp)) {
            throw new IllegalArgumentException("模型接口地址必须使用 HTTPS，或本机 HTTP");
        }
        String model = name == null ? "" : name.trim();
        if (!model.matches("[a-zA-Z0-9._:/-]{1,100}")) {
            throw new IllegalArgumentException("请填写有效的模型名称");
        }
        String cleanKey = key == null ? "" : key.trim();
        if (!cleanKey.isEmpty() && !cleanKey.matches("[!-~]{1,512}")) {
            throw new IllegalArgumentException("API Key 不能包含空格或换行");
        }
        return new Connection(endpoint, model, cleanKey);
    }

    private Connection current() {
        var stored = stored();
        return connection(stored.getOrDefault(ENDPOINT_KEY, startup.endpoint.toString()),
                stored.getOrDefault(MODEL_KEY, startup.name),
                stored.getOrDefault(API_KEY, startup.key));
    }

    public Status status() {
        var stored = stored();
        boolean persisted = !stored.isEmpty();
        String endpoint = stored.getOrDefault(ENDPOINT_KEY, startup.endpoint.toString());
        String name = stored.getOrDefault(MODEL_KEY, startup.name);
        String key = stored.getOrDefault(API_KEY, startup.key);
        try {
            var connection = connection(endpoint, name, key);
            return new Status(connection.endpoint.toString(), connection.name, connection.ready(),
                    connection.ready() && !persisted, persisted, null);
        } catch (IllegalArgumentException e) {
            return new Status(endpoint, name, false, false, persisted, e.getMessage());
        }
    }

    public Status restore() {
        try {
            store.delete(ENDPOINT_KEY);
            store.delete(MODEL_KEY);
            store.delete(API_KEY);
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "无法清除已保存的模型配置");
        }
        return status();
    }

    public Status test() {
        check(current());
        return status();
    }

    public Status activate(Settings settings) {
        return activate(null, settings);
    }

    public Status activate(UUID updatedBy, Settings settings) {
        if (settings == null) throw new IllegalArgumentException("缺少模型配置");
        var stored = stored();
        String endpointText = settings.endpoint() == null || settings.endpoint().isBlank()
                ? startup.endpoint.toString() : settings.endpoint().trim();
        String model = settings.name() == null ? "" : settings.name().trim();
        String key = settings.key() == null ? "" : settings.key().trim();
        String savedEndpoint = stored.getOrDefault(ENDPOINT_KEY, startup.endpoint.toString()).trim();
        String savedModel = stored.getOrDefault(MODEL_KEY, startup.name);
        if (key.isEmpty() && stored.containsKey(API_KEY)
                && savedEndpoint.equals(endpointText) && savedModel.equals(model)) {
            key = stored.get(API_KEY);
        }
        var next = connection(endpointText, model, key);
        if (next.key.isBlank() && !next.local()) throw new IllegalArgumentException("请填写 API Key");
        check(next);
        try {
            store.put(ENDPOINT_KEY, next.endpoint.toString(), updatedBy);
            store.put(MODEL_KEY, next.name, updatedBy);
            store.put(API_KEY, next.key, updatedBy);
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "无法保存模型配置，请检查数据库连接");
        }
        return status();
    }

    private void check(Connection connection) {
        var result = request(connection, "连接测试。只返回一个 JSON 对象，格式为 {\"ok\":true}。", "测试连接", 64);
        if (!result.path("ok").isBoolean() || !result.path("ok").booleanValue()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型已响应，但未通过 JSON 格式测试。");
        }
    }

    public JsonNode propose(String instruction, String text) {
        return request(active(), instruction, text, 8192);
    }

    private Connection active() {
        try {
            return current();
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
        }
    }

    public record Turn(String role, String content) {}
    public record Delta(boolean thinking, String text) {}
    public record Completion(String content, boolean truncated) {}

    /** 多轮对话，边接收边回调思考与正文片段；回调抛出的异常会中止请求。 */
    public Completion converse(List<Turn> turns, boolean thinking, Consumer<Delta> delta) {
        var connection = active();
        var builder = builder(connection, Duration.ofSeconds(120));
        var body = new LinkedHashMap<String, Object>();
        body.put("model", connection.name);
        body.put("response_format", Map.of("type", "json_object"));
        body.put("messages", turns);
        body.put("stream", true);
        if (deepSeek(connection)) {
            body.put("thinking", Map.of("type", thinking ? "enabled" : "disabled"));
            body.put("max_tokens", thinking ? 32768 : 16384);
        }
        builder.POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        try {
            var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (var stream = response.body()) {
                if (response.statusCode() != 200) throw failure(response.statusCode());
                var watchdog = Thread.startVirtualThread(() -> {
                    try {
                        Thread.sleep(STREAM_LIMIT);
                        stream.close();
                    } catch (InterruptedException | IOException ignored) {
                        // 正常结束时被中断
                    }
                });
                try {
                    boolean events = response.headers().firstValue("content-type").orElse("").contains("event-stream");
                    return events ? readEvents(stream, delta) : readMessage(stream, delta);
                } finally {
                    watchdog.interrupt();
                }
            }
        } catch (JacksonException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型接口返回了无法识别的数据。");
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型连接失败或超时，请检查模型配置。");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "模型请求已中断。");
        }
    }

    private Completion readEvents(InputStream stream, Consumer<Delta> delta) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
        var content = new StringBuilder();
        String finish = "";
        boolean done = false;
        for (String line = reader.readLine(); line != null; line = reader.readLine()) {
            if (!line.startsWith("data:")) continue;
            var data = line.substring(5).strip();
            if (data.equals("[DONE]")) {
                done = true;
                break;
            }
            var chunk = mapper.readTree(data);
            if (chunk.hasNonNull("error")) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型生成中断，请稍后重试。");
            }
            var choice = chunk.path("choices").path(0);
            var part = choice.path("delta");
            var reasoning = reasoning(part);
            if (!reasoning.isEmpty()) delta.accept(new Delta(true, reasoning));
            var text = part.path("content").asString("");
            if (!text.isEmpty()) {
                content.append(text);
                if (content.length() > 1_000_000) {
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型输出超出长度限制，请拆分需求后再试。");
                }
                delta.accept(new Delta(false, text));
            }
            if (choice.path("finish_reason").isString()) finish = choice.path("finish_reason").asString();
        }
        if (!done && finish.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型连接提前中断，请重试。");
        }
        return completion(content.toString(), finish, delta);
    }

    private Completion readMessage(InputStream stream, Consumer<Delta> delta) throws IOException {
        var choice = mapper.readTree(new String(stream.readAllBytes(), StandardCharsets.UTF_8)).path("choices").path(0);
        var message = choice.path("message");
        var reasoning = reasoning(message);
        if (!reasoning.isEmpty()) delta.accept(new Delta(true, reasoning));
        var content = message.path("content").asString("");
        if (!content.isEmpty()) delta.accept(new Delta(false, content));
        return completion(content, choice.path("finish_reason").asString(""), delta);
    }

    private static String reasoning(JsonNode node) {
        var text = node.path("reasoning_content").asString("");
        return text.isEmpty() ? node.path("reasoning").asString("") : text;
    }

    private static Completion completion(String content, String finish, Consumer<Delta> delta) {
        int end = content.indexOf("</think>");
        if (content.stripLeading().startsWith("<think>") && end >= 0) {
            delta.accept(new Delta(true, content.substring(content.indexOf("<think>") + 7, end)));
            content = content.substring(end + 8);
        }
        return new Completion(content, "length".equals(finish));
    }

    /** 从模型正文中取出 JSON 对象。 */
    public static JsonNode object(JsonMapper mapper, String content) {
        JsonNode node;
        try {
            node = parseJson(mapper, content);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("输出不是有效的 JSON：" + e.getOriginalMessage());
        }
        if (node == null || !node.isObject()) throw new IllegalArgumentException("输出必须是一个 JSON 对象");
        return node;
    }

    private static boolean deepSeek(Connection connection) {
        return connection.endpoint.getHost() != null && connection.endpoint.getHost().endsWith("deepseek.com");
    }

    private static HttpRequest.Builder builder(Connection connection, Duration timeout) {
        if (!connection.ready()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "尚未配置模型，请先在“模型设置”中填写 API Key 并测试保存。");
        }
        var builder = HttpRequest.newBuilder(connection.endpoint).timeout(timeout)
                .header("Content-Type", "application/json");
        if (!connection.key.isBlank()) {
            if (!connection.key.matches("[!-~]+")) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "服务端模型密钥格式无效，请检查配置。");
            }
            builder.header("Authorization", "Bearer " + connection.key);
        }
        return builder;
    }

    private static ResponseStatusException failure(int status) {
        String reason = switch (status) {
            case 400, 422 -> "请检查模型名称、接口和请求参数";
            case 401, 403 -> "请检查 API Key 和模型访问权限";
            case 402 -> "请检查模型账户余额";
            case 429 -> "请求过于频繁，请稍后再试";
            default -> "请检查模型服务是否可用";
        };
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型请求失败（" + status + "）：" + reason);
    }

    private JsonNode request(Connection connection, String instruction, String text, int maxTokens) {
        var builder = builder(connection, Duration.ofSeconds(60));
        var body = new LinkedHashMap<String, Object>();
        body.put("model", connection.name);
        body.put("response_format", Map.of("type", "json_object"));
        body.put("messages", List.of(Map.of("role", "system", "content", instruction),
                Map.of("role", "user", "content", text)));
        if (deepSeek(connection)) {
            body.put("thinking", Map.of("type", "disabled"));
            body.put("max_tokens", maxTokens);
            body.put("stream", false);
        }
        builder.POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        try {
            var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) throw failure(response.statusCode());
            var root = mapper.readTree(response.body());
            var choice = root.path("choices").path(0);
            if ("length".equals(choice.path("finish_reason").asString(""))) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型输出超出长度限制，请拆分需求后再试。");
            }
            var message = choice.path("message").path("content");
            if (!message.isString() || message.asString().isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型返回空内容，请调整描述或检查模型设置。");
            }
            JsonNode draft = parseJson(mapper, message.asString());
            if (draft == null || !draft.isObject()) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型未返回 JSON 对象。");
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

    private static JsonNode parseJson(JsonMapper mapper, String content) {
        var text = content.trim();
        if (text.startsWith("```")) {
            int line = text.indexOf('\n');
            if (line > 0) text = text.substring(line + 1).trim();
            if (text.endsWith("```")) text = text.substring(0, text.length() - 3).trim();
        }
        if (!text.startsWith("{")) {
            int start = text.indexOf('{'), end = text.lastIndexOf('}');
            if (start >= 0 && end > start) text = text.substring(start, end + 1);
        }
        return text.isBlank() ? null : mapper.readTree(text);
    }
}
