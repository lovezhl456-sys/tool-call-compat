import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.toolcall.compat.ArgumentChecks;
import dev.toolcall.compat.ToolCallStream;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 可选的付费示例。显式指定 --live 并提供 DEEPSEEK_API_KEY 后才会发出请求。
 * 首轮只允许查询固定样例编号，第二轮检查模型能否返回本地工具刚生成的校验值。
 */
class DeepSeekRoundTrip {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final URI ENDPOINT = URI.create("https://api.deepseek.com/chat/completions");
    private static final String INITIAL_REQUEST = """
            {
              "model": "deepseek-flash",
              "stream": true,
              "stream_options": {"include_usage": true},
              "thinking": {"type": "disabled"},
              "max_tokens": 256,
              "messages": [
                {"role": "system", "content": "只允许调用一次 lookup。取得工具结果后，只回复其中的 code 字段值，不能加任何其他内容。"},
                {"role": "user", "content": "请查询样例 D17 的校验码。"}
              ],
              "tools": [{
                "type": "function",
                "function": {
                  "name": "lookup",
                  "description": "查询样例编号的校验码",
                  "parameters": {
                    "type": "object",
                    "properties": {"id": {"type": "string", "enum": ["D17"]}},
                    "required": ["id"],
                    "additionalProperties": false
                  }
                }
              }]
            }
            """;

    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length != 1 || !"--live".equals(args[0])) {
            System.out.println("未联网。显式传入 --live 并配置 DEEPSEEK_API_KEY 才会发起最多两次计费请求。");
            return;
        }

        String key = readKey();
        ObjectNode body = (ObjectNode) JSON.readTree(INITIAL_REQUEST);
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()) {
            var first = request(http, key, body, 1);
            String code = appendLookupResult(body, first);
            var second = request(http, key, body, 2);
            require(second.kind() == ToolCallStream.Kind.TEXT && code.equals(second.text().strip()),
                    "结果未逐字匹配");
            System.out.println("verified=true requests=2 localLookups=1");
        }
    }

    private static String readKey() {
        String key = System.getenv("DEEPSEEK_API_KEY");
        require(key != null && !key.isBlank(), "没有提供测试密钥");
        // JDK 在拒绝非法请求头时可能把原值写进异常。先拒绝空白、控制字符和非 ASCII 字符。
        require(key.chars().allMatch(c -> c >= '!' && c <= '~'), "测试密钥格式无效，请检查环境变量");
        return key;
    }

    private static String appendLookupResult(ObjectNode body, ToolCallStream.Result first) throws IOException {
        require(first.kind() == ToolCallStream.Kind.NATIVE && first.calls().size() == 1,
                "首轮需要一条原生调用");
        var call = first.calls().getFirst();
        var schema = body.at("/tools/0/function/parameters");
        var parameters = ArgumentChecks.validate(call.arguments(), schema);
        require("lookup".equals(call.name()) && "D17".equals(parameters.path("id").asText()),
                "超出示例允许范围");

        String code = "H" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        var messages = body.withArray("messages");
        // 保留原生工具消息及推理字段用于续传，不把它们写入日志。
        messages.add(JSON.readTree(first.responseJson()).at("/choices/0/message"));
        messages.addObject()
                .put("role", "tool")
                .put("tool_call_id", call.id())
                .put("content", JSON.createObjectNode().put("code", code).toString());
        return code;
    }

    private static ToolCallStream.Result request(HttpClient http, String key, ObjectNode body, int round)
            throws IOException, InterruptedException {
        long start = System.nanoTime();
        long[] firstTextMs = {-1};
        var stream = new ToolCallStream(ToolCallStream.Protocol.CHAT, Set.of("lookup"), text -> {
            if (firstTextMs[0] < 0) {
                firstTextMs[0] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            }
        });
        var request = HttpRequest.newBuilder(ENDPOINT)
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + key)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream input = response.body()) {
            require(response.statusCode() == 200, "HTTP " + response.statusCode());
            String type = response.headers().firstValue("Content-Type").orElse("").split(";")[0].strip();
            require("text/event-stream".equalsIgnoreCase(type), "上游未返回 SSE");
            var result = stream.readSse(input);
            var usage = JSON.readTree(result.responseJson()).path("usage");
            System.out.printf("round=%d type=%s kind=%s firstTextMs=%d inputTokens=%d outputTokens=%d totalTokens=%d%n",
                    round, type, result.kind(), firstTextMs[0], usage.path("prompt_tokens").asInt(-1),
                    usage.path("completion_tokens").asInt(-1), usage.path("total_tokens").asInt(-1));
            return result;
        }
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new IllegalStateException(message);
    }
}
