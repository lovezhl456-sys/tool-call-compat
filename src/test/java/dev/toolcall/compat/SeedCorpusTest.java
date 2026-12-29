package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import static dev.toolcall.compat.StreamFixtures.*;
import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.*;

/** 以原始分片模拟工具语法误入正文。测试名称只显示样本编号。 */
class SeedCorpusTest {
    private static final String SHA256 = "d2db03f0d34dad58d0e97de8437f2176abc00660b3c7dba6ed7ba0f43fe6e74d";
    private static final String OPEN = "<seed:tool_call>";
    private static final String CLOSE_THINK = "</seed:think>";

    private record Sample(String id, Set<String> tools, String kind, String visible, List<String> names,
                          JsonNode arguments, List<String> pieces, JsonNode plans) {
        static Sample parse(String line) {
            var row = Json.object(line, Code.PROTOCOL);
            return new Sample(row.get("id").textValue(), Set.copyOf(strings(row.get("tools"))),
                    row.get("kind").textValue(), row.get("visible").textValue(), strings(row.get("names")),
                    row.get("arguments"), strings(row.get("pieces")), row.get("plans"));
        }

        private static List<String> strings(JsonNode array) {
            return array.valueStream().map(JsonNode::textValue).toList();
        }

        @Override public String toString() { return id; }

        List<String> split(String plan, String raw) {
            if (plan.equals("whole")) return List.of(raw);
            if (plan.equals("per_token")) return pieces;
            if (plan.equals("per_codepoint")) return raw.codePoints().mapToObj(Character::toString).toList();
            var result = new ArrayList<String>();
            int start = 0;
            for (var count : plans.get(plan)) {
                int end = start + count.intValue();
                assertTrue(end > start && end <= pieces.size(), id);
                result.add(String.join("", pieces.subList(start, end)));
                start = end;
            }
            assertEquals(pieces.size(), start, id);
            return result;
        }
    }

    static List<Sample> samples() throws Exception {
        try (var input = SeedCorpusTest.class.getResourceAsStream("/seed/cases.jsonl")) {
            assertNotNull(input);
            byte[] bytes = input.readAllBytes();
            assertEquals(SHA256, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
            var rows = new String(bytes, StandardCharsets.UTF_8).lines().map(Sample::parse).toList();
            assertEquals(63, rows.size());
            assertEquals(63, rows.stream().map(Sample::id).distinct().count());
            assertEquals(1506, rows.stream().mapToInt(row -> row.plans.size()).sum());
            return rows;
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("samples")
    void replayEachPlan(Sample row) {
        String raw = String.join("", row.pieces);
        int start = 0;
        if (raw.startsWith("<seed:think>")) {
            int close = raw.indexOf(CLOSE_THINK);
            start = close < 0 ? raw.length() : close + CLOSE_THINK.length();
        }
        for (var plan : row.plans.properties()) {
            var parts = row.split(plan.getKey(), raw);
            String label = row.id + "/" + plan.getKey();
            replay(row, Protocol.CHAT, parts, raw, start, label);
            // Responses 的 reasoning 是独立项，只向 output_text 投放可见部分。未闭合推理没有正文。
            if (!row.kind.equals("INCOMPLETE")) {
                replay(row, Protocol.RESPONSES, skipPrefix(parts, start), raw.substring(start), 0, label);
            }
        }
    }

    private static List<String> skipPrefix(List<String> parts, int remaining) {
        if (remaining == 0) return parts;
        var result = new ArrayList<String>();
        for (String part : parts) {
            int skip = Math.min(part.length(), remaining);
            remaining -= skip;
            if (skip < part.length()) result.add(part.substring(skip));
        }
        return result;
    }

    private static void replay(Sample row, Protocol protocol, List<String> parts,
                               String raw, int body, String label) {
        var shown = new StringBuilder();
        var safe = new StringBuilder();
        var compat = new ToolCallStream(protocol, row.tools, shown::append);
        var strict = guarded(protocol, row.tools, safe::append);
        if (protocol == Protocol.CHAT) {
            compat.separateLeadingThink();
            strict.separateLeadingThink();
        }
        String marker = row.id.endsWith("content-with-marker-in-code-fence") ? "<tool_call>" : OPEN;
        int start = raw.indexOf(marker, body);
        int offset = 0;
        boolean blocked = false;
        for (var part : parts) {
            if (part.isEmpty()) continue;
            String event = protocol == Protocol.CHAT ? delta(part)
                    : Json.obj().put("type", "response.output_text.delta").put("output_index", 0)
                            .put("content_index", 0).put("delta", part).toString();
            compat.acceptData(event);
            offset += part.length();
            if (blocked) continue;
            if (start >= 0 && offset >= start + marker.length()) {
                var error = assertThrows(BlockedText.class, () -> strict.acceptData(event), label);
                assertEquals(BlockReason.TOOL_MARKUP, error.reason(), label);
                assertTrue(raw.substring(body, start).contentEquals(safe), label);
                assertThrows(IllegalStateException.class, strict::finish, label);
                blocked = true;
            } else {
                strict.acceptData(event);
            }
        }
        assertEquals(start >= 0, blocked, label);
        if (!blocked) checkResult(row, protocol, strict, safe, raw, label);
        checkResult(row, protocol, compat, shown, raw, label);
    }

    private static Result finish(ToolCallStream stream, Protocol protocol, String raw) {
        return protocol == Protocol.CHAT ? end(stream) : completeResponse(stream, raw);
    }

    private static void checkResult(Sample row, Protocol protocol, ToolCallStream stream,
                                    StringBuilder shown, String raw, String label) {
        if (row.kind.equals("PARTIAL_MARKUP") || row.kind.equals("INCOMPLETE")) {
            var error = assertThrows(Failure.class, () -> finish(stream, protocol, raw), label);
            assertEquals(Code.valueOf(row.kind), error.code(), label);
            assertTrue(shown.indexOf("<seed:") < 0 && shown.indexOf("</seed:") < 0, label);
            assertThrows(IllegalStateException.class, stream::finish, label);
            return;
        }
        var result = finish(stream, protocol, raw);
        assertEquals(Kind.valueOf(row.kind), result.kind(), label);
        assertTrue(result.calls().isEmpty(), label);
        assertTrue(row.visible.equals(result.text()) && row.visible.contentEquals(shown), label);
        assertEquals(row.names.size(), result.candidates().size(), label);
        for (int i = 0; i < row.names.size(); i++) {
            var candidate = result.candidates().get(i);
            assertEquals("seed-xml", candidate.format(), label);
            assertTrue(row.names.get(i).equals(candidate.name()), label);
            assertTrue(row.arguments.get(i).equals(Json.arguments(candidate.arguments())), label);
        }
    }
}
