package dev.toolcall.compat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Set;

import static dev.toolcall.compat.StreamFixtures.*;
import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.*;

class SeedXmlTest {
    private static final String OPEN = "<seed:tool_call>";
    private static final String CLOSE = "</seed:tool_call>";
    private static final String CALL = OPEN + "\n  <function name=\"lookup\">\n"
            + "    <parameter name=\"id\" string=\"true\">0007</parameter>\n  </function>\n" + CLOSE;

    @Test
    void everySplitHidesOnlyTheSeedCall() {
        String input = "开始" + CALL + "结束";
        for (int i = 0; i <= input.length(); i++) {
            var result = pieces(input.substring(0, i), input.substring(i));
            assertEquals(Kind.REVIEW, result.kind());
            assertEquals("开始结束", result.text());
            assertEquals(1, result.candidates().size());
            var candidate = result.candidates().getFirst();
            assertEquals("seed-xml", candidate.format());
            assertEquals("lookup", candidate.name());
            assertEquals("0007", Json.arguments(candidate.arguments()).path("id").textValue());
            assertTrue(result.calls().isEmpty());
            assertFalse(result.responseJson().contains(OPEN));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"<seed:tool_call>", "</seed:tool_call>", "&lt;seed:tool_call&gt;", "<seed:tool_call "})
    void stopAtFirstMarkerEvenWithoutTools(String marker) {
        var shown = new StringBuilder();
        var stream = guarded(Protocol.CHAT, Set.of(), shown::append);
        stream.acceptData(delta("开始"));
        for (int i = 0; i < marker.length() - 1; i++) stream.acceptData(delta(marker.substring(i, i + 1)));
        assertEquals("开始", shown.toString());
        var error = assertThrows(BlockedText.class,
                () -> stream.acceptData(delta(marker.substring(marker.length() - 1) + "尾句")));
        assertEquals(BlockReason.TOOL_MARKUP, error.reason());
        assertEquals("开始", shown.toString());
        assertThrows(IllegalStateException.class, stream::finish);
    }

    @Test
    void preserveLiteralDataAndRespectExplicitTypes() {
        String raw = "\n[1,2] &amp; 原文\r\n";
        var result = pieces(OPEN + "<function=lookup><parameter=id>" + raw + "</parameter></function>" + CLOSE);
        assertEquals(raw, Json.arguments(result.candidates().getFirst().arguments()).get("id").textValue());
        String typed = CALL.replace("string=\"true\"", "string=\"false\"");
        var array = pieces(typed.replace("0007", "[1,2]"));
        assertTrue(Json.arguments(array.candidates().getFirst().arguments()).get("id").isArray());
        assertEquals(Code.BAD_ARGUMENTS, assertThrows(Failure.class, () -> pieces(typed)).code());
        assertEquals(2, pieces(CALL + CALL).candidates().size());
    }

    @Test
    void nativeMirrorKeepsOnlyTheNativeIdentity() {
        String envelope = """
                {"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[
                  {"type":"function","id":"A","function":{"name":"lookup","arguments":"{\\"id\\":\\"0007\\"}"}}]}}]}
                """;
        var root = Json.object(envelope, Code.PROTOCOL);
        var message = (ObjectNode) root.at("/choices/0/message");
        message.put("content", CALL);
        var stream = new ToolCallStream(Protocol.CHAT, Set.of("lookup"), text -> fail("不应有正文"));
        var result = stream.readJson(root.toString());
        assertEquals(Kind.NATIVE, result.kind());
        assertEquals("A", result.calls().getFirst().id());
        assertEquals(Set.of(Notice.MIRRORED_TEXT), result.notices());
        message.put("content", CALL.replace("0007", "0008"));
        var other = new ToolCallStream(Protocol.CHAT, Set.of("lookup"), text -> fail("不应有正文"));
        assertEquals(Code.CONFLICT, assertThrows(Failure.class, () -> other.readJson(root.toString())).code());
    }

    @Test
    void ambiguousOrBrokenBlocksFailAsOneBatch() {
        for (String invalid : new String[]{CALL.replace("</function>", ""), OPEN + "{}" + CLOSE,
                OPEN + "<function=lookup></function><function=lookup></function>" + CLOSE}) {
            assertEquals(Code.PARTIAL_MARKUP, assertThrows(Failure.class, () -> pieces(CALL, invalid)).code());
        }
        assertEquals(Code.UNLISTED_TOOL, assertThrows(Failure.class,
                () -> pieces(CALL.replace("lookup", "unknown"))).code());
        String duplicate = CALL.replace("</function>", "<parameter=id>7</parameter></function>");
        assertEquals(Code.BAD_ARGUMENTS, assertThrows(Failure.class, () -> pieces(duplicate)).code());
    }
}
