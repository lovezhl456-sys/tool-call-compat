package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static dev.toolcall.compat.StreamFixtures.delta;
import static dev.toolcall.compat.StreamFixtures.end;
import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.*;

class ChatPartsTest {
    private static final Set<String> TOOLS = Set.of("lookup");
    private static final String PRIVATE = "[{unquoted: 2}]<tool_call>lookup()";

    private static String message(String fields) {
        return "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{" + fields + "}}]}";
    }

    private static JsonNode normalized(Result result) {
        return Json.parse(result.responseJson(), Code.PROTOCOL).at("/choices/0/message");
    }

    @Test
    void typedPartsKeepReasoningOutOfCallbacksAndJoinVisibleText() {
        String data = """
                "content":[{"type":"text","text":"见"},{"type":"think","think":"<tool_call>"},
                           {"type":"text","text":"下文"}]
                """;
        for (boolean guard : new boolean[]{false, true}) {
            for (boolean streamed : new boolean[]{false, true}) {
                var seen = new StringBuilder();
                var stream = guard ? guarded(Protocol.CHAT, TOOLS, seen::append)
                        : new ToolCallStream(Protocol.CHAT, TOOLS, seen::append);
                assertEquals(Code.PROTOCOL, assertThrows(Failure.class, () ->
                        new ToolCallStream(Protocol.CHAT, TOOLS, seen::append).readJson(message(data))).code());
                stream.allowChatParts();
                Result result;
                if (streamed) {
                    stream.acceptData("{\"choices\":[{\"delta\":{" + data + "}}]}");
                    result = end(stream);
                } else result = stream.readJson(message(data));
                assertEquals(Kind.TEXT, result.kind());
                assertEquals("见下文", seen.toString());
                assertEquals("见下文", result.text());
                assertEquals("见下文", normalized(result).get("content").textValue());
                assertEquals("<tool_call>", normalized(result).get("reasoning_content").textValue());
            }
        }
    }

    @Test
    void aMarkerCanSpanTextPartsAndFrames() {
        var seen = new StringBuilder();
        var stream = guarded(Protocol.CHAT, TOOLS, seen::append).allowChatParts();
        stream.acceptData(delta("开头<mi"));
        var error = assertThrows(BlockedText.class, () -> stream.acceptData("""
                {"choices":[{"delta":{"content":[{"type":"text","text":"nimax:tool"},
                     {"type":"think","think":"hidden"},{"type":"text","text":"_call>尾句"}]}}]}
                """));
        assertEquals(BlockReason.TOOL_MARKUP, error.reason());
        assertEquals("开头", seen.toString());
    }

    @Test
    void unsupportedOrAmbiguousPartsCannotBecomeText() {
        for (var fields : new String[]{"\"content\":[{\"type\":\"audio\"}]","\"content\":[{\"type\":\"text\"}]",
                "\"content\":[{\"type\":\"think\",\"think\":{}}]"}) {
            rejected(Code.PROTOCOL, fields);
        }
        rejected(Code.REFUSAL, "\"content\":[{\"type\":\"refusal\"}]");
        rejected(Code.CONFLICT, "\"reasoning_content\":\"a\",\"content\":[{\"type\":\"think\",\"think\":\"b\"}]");
        rejected(Code.CONFLICT, "\"reasoning_content\":\"a\",\"content\":\"<think>b</think>text\"");
        rejected(Code.CONFLICT, "\"content\":\"<think><think>nested</think></think>text\"");
        rejected(Code.INCOMPLETE, "\"content\":\"<think>unfinished\"");
    }

    private static void rejected(Code expected, String fields) {
        var stream = guarded(Protocol.CHAT, TOOLS, s -> fail("不应回调")).allowChatParts().separateLeadingThink();
        assertEquals(expected, assertThrows(Failure.class, () -> stream.readJson(message(fields))).code());
    }

    @Test
    void onlyAnExplicitlyEnabledLeadingBlockIsSeparatedAtEverySplit() {
        String visible = "结果🙂例如<think>示例</think>";
        String raw = "<think>" + PRIVATE + "</think>" + visible;
        for (int split = 0; split <= raw.length(); split++) {
            var seen = new StringBuilder();
            var stream = guarded(Protocol.CHAT, TOOLS, seen::append).separateLeadingThink();
            stream.acceptData(delta(raw.substring(0, split)));
            stream.acceptData(delta(raw.substring(split)));
            var result = end(stream);
            assertEquals(visible, result.text());
            assertEquals(visible, seen.toString());
            assertEquals(PRIVATE, normalized(result).path("reasoning_content").textValue());
            assertFalse(result.toString().contains(PRIVATE));
        }
        String plain = "<think>示例</think>";
        assertEquals(plain, StreamFixtures.pieces(plain).text());
        var stream = guarded(Protocol.CHAT, TOOLS, ignored -> {});
        stream.acceptData(delta(plain));
        assertThrows(IllegalStateException.class, stream::separateLeadingThink);
        assertThrows(IllegalStateException.class, stream::allowChatParts);
        assertEquals(plain, end(stream).text());
        var responses = guarded(Protocol.RESPONSES, TOOLS, ignored -> {});
        assertThrows(IllegalStateException.class, responses::separateLeadingThink);
        assertThrows(IllegalStateException.class, responses::allowChatParts);
    }

    @Test
    void nativeCallRemainsSeparateAndVisibleMarkersStillBlock() {
        String fields = "\"content\":\"<think>" + PRIVATE + "</think>\",\"tool_calls\":["
                + "{\"id\":\"t1\",\"type\":\"function\",\"function\":{\"name\":\"lookup\",\"arguments\":\"{}\"}}]";
        for (boolean guard : new boolean[]{false,true}) {
            var seen = new StringBuilder();
            var stream = guard ? guarded(Protocol.CHAT, TOOLS, seen::append)
                    : new ToolCallStream(Protocol.CHAT, TOOLS, seen::append);
            var result = stream.separateLeadingThink().readJson(message(fields));
            assertEquals(Kind.NATIVE, result.kind());
            assertEquals("t1", result.calls().getFirst().id());
            assertTrue(seen.isEmpty());
            assertTrue(normalized(result).path("content").isNull());
        }
        var stream = guarded(Protocol.CHAT, TOOLS, ignored -> fail("不应回调")).separateLeadingThink();
        assertThrows(BlockedText.class, () -> stream.acceptData(delta("<think>x</think><tool_call>")));
    }
}
