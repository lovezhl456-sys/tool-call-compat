package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;

import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.*;

/** 只取上游记录的输出和切分。正文拦截与从模型文本中还原调用是不同断言。 */
class BellwetherTest {
    private static final String SHA256 = "a3a6895a70fb24a912d54002de014e9a5b67fe436430250c3bf93e30f82fa601";
    private static final Pattern CALLS = Pattern.compile(
            "<tool_call>.*?</tool_call>|<｜DSML｜(tool|function)_calls>.*?</｜DSML｜\\1_calls>", Pattern.DOTALL);

    private record Fixture(String id, Set<String> tools, List<String> pieces, JsonNode plans,
                           JsonNode calls, String raw, String marker, BlockReason reason) {
        static Fixture parse(String line) {
            var row = Json.object(line, Code.PROTOCOL);
            String id = row.get("id").textValue();
            Set<String> names = new HashSet<>();
            row.get("tools").forEach(n -> names.add(n.textValue()));
            List<String> pieces = row.get("pieces").valueStream().map(JsonNode::textValue).toList();
            String raw = String.join("", pieces);
            JsonNode calls = row.get("calls");
            // 对照样本仍然是正常的上游正文。严格出口按本地策略拦截其中的工具语法。
            String marker = null;
            BlockReason reason = null;
            if (!calls.isEmpty() || id.endsWith("/content-with-marker-in-code-fence")) {
                marker = raw.contains("<｜DSML｜") ? "<｜DSML｜" : "<tool_call>";
                reason = BlockReason.TOOL_MARKUP;
            } else if (id.endsWith("/native-call-shaped-json-in-prose-stays-content")) {
                marker = raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1);
                reason = BlockReason.TOOL_JSON;
            } else if (id.endsWith("/native-name-and-arguments-on-lines-stay-content")) {
                marker = "get_weather\n{";
                reason = BlockReason.NAMED_CALL;
            }
            if (marker != null) assertTrue(raw.contains(marker), id);
            return new Fixture(id, names, pieces, row.get("plans"), calls, raw, marker, reason);
        }

        @Override public String toString() { return id; }

        List<String> split(String plan) {
            if (plan.equals("whole")) return List.of(raw);
            if (plan.equals("per_token")) return pieces;
            List<String> result = new ArrayList<>();
            int index = 0;
            for (var length : plans.get(plan)) {
                int end = index + length.intValue();
                assertTrue(end > index && end <= pieces.size(), id);
                result.add(String.join("", pieces.subList(index, end)));
                index = end;
            }
            assertEquals(pieces.size(), index, id);
            return result;
        }
    }

    static List<Fixture> fixtures() throws Exception {
        try (var input = BellwetherTest.class.getResourceAsStream("/bellwether/cases.jsonl")) {
            assertNotNull(input);
            byte[] bytes = input.readAllBytes();
            assertEquals(SHA256, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
            var rows = new String(bytes, StandardCharsets.UTF_8).lines().map(Fixture::parse).toList();
            assertEquals(106, rows.size());
            assertEquals(106, rows.stream().map(Fixture::id).distinct().count());
            assertEquals(4710, rows.stream().mapToInt(r -> r.plans.size()).sum());
            assertEquals(69, rows.stream().filter(r -> !r.calls.isEmpty()).count());
            assertEquals(16, rows.stream().filter(r -> r.calls.size() > 1).count());
            assertEquals(7, rows.stream().filter(r -> r.calls.isEmpty() && r.reason != null).count());
            return rows;
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("fixtures")
    void replayRecordedPlans(Fixture row) {
        for (var plan : row.plans.properties()) {
            List<String> pieces = row.split(plan.getKey());
            assertEquals(row.raw, String.join("", pieces), row.id);
            for (Protocol protocol : Protocol.values()) {
                String label = row.id + " " + plan.getKey() + " " + protocol;
                var ordinary = new StringBuilder();
                var guarded = new StringBuilder();
                var example = new StringBuilder();
                var compat = new ToolCallStream(protocol, row.tools, ordinary::append);
                var strict = ToolCallStream.guarded(protocol, row.tools, guarded::append);
                var tutorial = ToolCallStream.guarded(protocol, row.tools, example::append).allowFencedExamples();
                int start = row.marker == null ? -1 : row.raw.indexOf(row.marker);
                int trigger = start < 0 ? -1 : start + row.marker.length();
                int offset = 0;
                boolean blocked = false;
                boolean glm = !row.calls.isEmpty() && row.id.startsWith("glm-4.7/");
                boolean partial = false;
                for (var piece : pieces) {
                    if (piece.isEmpty()) continue;
                    offset += piece.length();
                    String event = protocol == Protocol.CHAT ? StreamFixtures.delta(piece)
                            : Json.obj().put("type", "response.output_text.delta").put("output_index", 0)
                                    .put("content_index", 0).put("delta", piece).toString();
                    tutorial.acceptData(event);
                    assertTrue(example.isEmpty(), label);
                    // GLM 紧接标记发送裸函数名。原兼容解析器在读到名字首字符时安全失败。
                    if (!partial && glm && offset > trigger) {
                        var error = assertThrows(Failure.class, () -> compat.acceptData(event), label);
                        assertEquals(Code.PARTIAL_MARKUP, error.code(), label);
                        assertEquals(row.raw.substring(0, start), ordinary.toString(), label);
                        assertThrows(IllegalStateException.class, compat::finish, label);
                        partial = true;
                    } else if (!partial) {
                        compat.acceptData(event);
                    }
                    if (blocked) continue;
                    if (start >= 0 && offset >= trigger) {
                        var failure = assertThrows(BlockedText.class, () -> strict.acceptData(event), label);
                        assertEquals(row.reason, failure.reason(), label);
                        assertEquals(row.raw.substring(0, start), guarded.toString(), label);
                        assertThrows(IllegalStateException.class, strict::finish, label);
                        blocked = true;
                    } else {
                        strict.acceptData(event);
                        if (start >= 0) assertTrue(guarded.length() <= start, label);
                    }
                }
                assertEquals(row.reason != null, blocked, label);
                if (!blocked) {
                    var result = end(strict, protocol, row.raw);
                    assertEquals(Kind.TEXT, result.kind(), label);
                    assertEquals(row.raw, guarded.toString(), label);
                    assertEquals(row.raw, result.text(), label);
                }
                assertEquals(glm, partial, label);
                if (!partial) checkCompat(row, compat, protocol, ordinary, label);
                // 保留默认严格判据。只在显式技术讲解中额外放行完整的围栏示例。
                if (row.reason == null || row.id.endsWith("/content-with-marker-in-code-fence")) {
                    var result = end(tutorial, protocol, row.raw);
                    assertEquals(Kind.TEXT, result.kind(), label);
                    assertEquals(row.raw, result.text(), label);
                    assertEquals(row.raw, example.toString(), label);
                } else {
                    var error = assertThrows(BlockedText.class, () -> end(tutorial, protocol, row.raw), label);
                    assertEquals(row.reason, error.reason(), label);
                    assertTrue(example.isEmpty(), label);
                }
            }
        }
        if (!row.calls.isEmpty()) checkNative(row);
    }

    // 同一份参考调用走原生字段时必须保留。编号由测试生成，不将正文补造成调用。
    private static void checkNative(Fixture row) {
        var chat = Json.obj();
        var message = chat.putArray("choices").addObject().put("finish_reason", "tool_calls")
                .putObject("message").put("role", "assistant").putNull("content");
        var calls = message.putArray("tool_calls");
        var responses = Json.obj().put("status", "completed");
        var output = responses.putArray("output");
        var expected = new ArrayList<Call>();
        for (var function : row.calls) {
            String id = "case_" + expected.size();
            String name = function.get("name").textValue();
            String args = function.get("arguments").textValue();
            calls.addObject().put("type", "function").put("id", id).set("function", function);
            output.addObject().put("type", "function_call").put("id", "item_" + id)
                    .put("call_id", id).put("name", name).put("arguments", args);
            expected.add(new Call(id, name, args));
        }
        for (Protocol protocol : Protocol.values()) {
            for (var stream : List.of(new ToolCallStream(protocol, row.tools, text -> fail(row.id)),
                    ToolCallStream.guarded(protocol, row.tools, text -> fail(row.id)))) {
                var result = stream.readJson((protocol == Protocol.CHAT ? chat : responses).toString());
                assertEquals(Kind.NATIVE, result.kind(), row.id);
                assertEquals(expected, result.calls(), row.id);
                assertTrue(result.candidates().isEmpty(), row.id);
            }
        }
    }

    private static Result end(ToolCallStream stream, Protocol protocol, String text) {
        return protocol == Protocol.CHAT ? StreamFixtures.end(stream) : StreamFixtures.completeResponse(stream, text);
    }

    private static void checkCompat(Fixture row, ToolCallStream stream, Protocol protocol,
                                    StringBuilder visible, String label) {
        var result = end(stream, protocol, row.raw);
        assertTrue(result.calls().isEmpty(), label);
        assertEquals(result.text(), visible.toString(), label);
        if (row.reason == BlockReason.TOOL_JSON) {
            assertEquals(Kind.REVIEW, result.kind(), label);
            assertEquals(row.raw.replace(row.marker, ""), result.text(), label);
            assertEquals(1, result.candidates().size(), label);
            var candidate = result.candidates().getFirst();
            assertEquals("get_weather", candidate.name(), label);
            assertEquals(Json.obj().put("city", "Paris"), Json.arguments(candidate.arguments()), label);
        } else if (row.calls.isEmpty()) {
            assertEquals(Kind.TEXT, result.kind(), label);
            assertEquals(row.raw, result.text(), label);
        } else {
            assertEquals(Kind.REVIEW, result.kind(), label);
            assertEquals(CALLS.matcher(row.raw).replaceAll(""), result.text(), label);
            assertEquals(row.calls.size(), result.candidates().size(), label);
            for (int i = 0; i < row.calls.size(); i++) {
                var want = row.calls.get(i);
                var actual = result.candidates().get(i);
                assertEquals(want.path("name").textValue(), actual.name(), label);
                assertEquals(Json.arguments(want.path("arguments").asText()), Json.arguments(actual.arguments()), label);
            }
        }
    }
}
