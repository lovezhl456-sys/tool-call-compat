package dev.toolcall.compat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.*;

/** 模拟上游把原始模型输出误放到正文。每条样本都独立检查阻断时点和回调全文。 */
class CommunityCorpusTest {
    private static final String SHA256 = "171749dbcc802c955791645975a6049c1e01c96b41c2e4819bc64f95d7fbac85";

    private record Fixture(String id, String text, Set<String> tools, String marker) {
        static Fixture parse(String line) {
            var row = Json.object(line, Code.PROTOCOL);
            var tools = new HashSet<String>();
            row.get("tools").forEach(name -> tools.add(name.textValue()));
            return new Fixture(row.get("id").textValue(), row.get("raw_output").textValue(),
                    tools, row.get("first_marker").textValue());
        }

        @Override public String toString() { return id; }
    }

    static List<Fixture> fixtures() throws IOException, NoSuchAlgorithmException {
        try (var input = CommunityCorpusTest.class.getResourceAsStream("/canitoolcall/cases.jsonl")) {
            assertNotNull(input, "缺少社区回归样本");
            byte[] bytes = input.readAllBytes();
            assertEquals(SHA256, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
            var rows = new String(bytes, StandardCharsets.UTF_8).lines().map(Fixture::parse).toList();
            assertEquals(255, rows.size());
            assertEquals(255, rows.stream().map(Fixture::id).distinct().count());
            assertEquals(29, rows.stream().filter(r -> "<｜tool▁calls▁begin｜>".equals(r.marker)).count());
            assertEquals(32, rows.stream().filter(r -> r.marker == null).count());
            return rows;
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("fixtures")
    void rawOutputInContent(Fixture fixture) {
        for (Protocol protocol : Protocol.values()) {
            replay(fixture, protocol, false);
            replay(fixture, protocol, true);
            checkExamples(fixture, protocol);
        }
    }

    private static void checkExamples(Fixture row, Protocol protocol) {
        var visible = new StringBuilder();
        var stream = guarded(protocol, row.tools, visible::append).allowFencedExamples();
        if (protocol == Protocol.CHAT) stream.acceptData(StreamFixtures.delta(row.text));
        assertTrue(visible.isEmpty());
        if (row.marker != null) {
            var error = assertThrows(BlockedText.class, () -> {
                if (protocol == Protocol.CHAT) StreamFixtures.end(stream);
                else StreamFixtures.completeResponse(stream, row.text);
            });
            assertEquals(BlockReason.TOOL_MARKUP, error.reason());
            assertTrue(visible.isEmpty());
        } else {
            var result = protocol == Protocol.CHAT ? StreamFixtures.end(stream) : StreamFixtures.completeResponse(stream, row.text);
            assertEquals(Kind.TEXT, result.kind());
            assertEquals(row.text, visible.toString());
        }
    }

    private static void replay(Fixture row, Protocol protocol, boolean split) {
        String mode = row.id + " " + protocol + (split ? " 逐码点" : " 整段");
        var visible = new StringBuilder();
        var stream = guarded(protocol, row.tools, visible::append);
        int start = row.marker == null ? -1 : row.text.indexOf(row.marker);
        int stop = start < 0 ? -1 : start + row.marker.length();
        for (int i = 0; i < row.text.length();) {
            int end = split ? row.text.offsetByCodePoints(i, 1) : row.text.length();
            String piece = row.text.substring(i, end);
            String event = protocol == Protocol.CHAT ? StreamFixtures.delta(piece)
                    : Json.obj().put("type", "response.output_text.delta").put("output_index", 0)
                            .put("content_index", 0).put("delta", piece).toString();
            if (stop >= 0 && end >= stop) {
                // 必须在标记刚完整的这次调用内停止。等到 finish 才失败也算漏出。
                var blocked = assertThrows(BlockedText.class, () -> stream.acceptData(event), mode);
                assertEquals(BlockReason.TOOL_MARKUP, blocked.reason(), mode);
                assertEquals(row.text.substring(0, start), visible.toString(), mode);
                assertThrows(IllegalStateException.class, stream::finish, mode);
                return;
            }
            stream.acceptData(event);
            if (start >= 0) assertTrue(visible.length() <= start, mode);
            i = end;
        }
        assertNull(row.marker, mode);
        var result = protocol == Protocol.CHAT ? StreamFixtures.end(stream) : StreamFixtures.completeResponse(stream, row.text);
        assertEquals(Kind.TEXT, result.kind(), mode);
        assertEquals(row.text, result.text(), mode);
        assertEquals(row.text, visible.toString(), mode);
    }
}
