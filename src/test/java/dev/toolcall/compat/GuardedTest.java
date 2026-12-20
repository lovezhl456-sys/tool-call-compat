package dev.toolcall.compat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static dev.toolcall.compat.StreamFixtures.delta;
import static dev.toolcall.compat.StreamFixtures.end;
import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.*;

class GuardedTest {
    private static final Set<String> TOOLS = Set.of("lookup", "lookup.more");
    private static final String BEFORE = "我查一下。🙂";
    private static final String AFTER = "已为您办理。";
    private static final String TOOL = "{\"name\":\"lookup\",\"arguments\":{\"id\":\"0007\"}}";

    private static void assertBlocked(List<String> parts, String expectedPrefix, BlockReason reason) {
        var shown = new StringBuilder();
        var stream = guarded(Protocol.CHAT, TOOLS, shown::append);
        var error = assertThrows(BlockedText.class, () -> {
            for (String piece : parts) stream.acceptData(delta(piece));
        });
        assertEquals(reason, error.reason());
        assertEquals(expectedPrefix, shown.toString());
        assertThrows(IllegalStateException.class, () -> stream.acceptData(delta(AFTER)));
        assertThrows(IllegalStateException.class, stream::finish);
        assertEquals(expectedPrefix, shown.toString());
    }

    @Test
    void everySplitStopsBeforeMarkerAndSameFrameSuffix() {
        int tested = 0;
        for (String marker : List.of("<tool_call>lookup<arg_key>id</arg_key><arg_value>7</arg_value></tool_call>",
                "<tool_call><function=lookup></function></tool_call>", "<qwen:tool_call>",
                "<tool_calls>", "<tool_call name='lookup'>", "<function_calls>", "<invoke name='lookup'>", "<function=lookup>",
                "<｜DSML｜ calls>", "<||DSML|| invoke", "</｜｜DSML｜｜ calls>", "<|DSML|",
                "<arg_key>id", "</arg_key>", "<arg_value>7", "</arg_value>",
                "<parameter=id>", "</tool_call>", "&lt;tool_call&gt;")) {
            String raw = BEFORE + marker + AFTER;
            for (int i = 0; i <= raw.length(); i++) {
                assertBlocked(List.of(raw.substring(0, i), raw.substring(i)), BEFORE, BlockReason.TOOL_MARKUP);
                tested++;
            }
            assertBlocked(units(raw), BEFORE, BlockReason.TOOL_MARKUP);
        }
        System.out.println("guarded two-piece splits=" + tested);
    }

    private static List<String> units(String text) {
        return text.chars().mapToObj(c -> String.valueOf((char) c)).toList();
    }

    @Test
    void providerBoundariesStopBeforeTheFirstCharacterEvenWithNoTools() {
        for (String marker : List.of("<minimax:tool_call>", "]<]minimax[>[", "[TOOL_CALLS]",
                "<|tool_calls_section_begin|>", "<|tool_call_argument_begin|>", "<|tool_call_end|>",
                "<tool_call_begin>", "<tool_call_end>", "<tool_call_id>", "</tool_call_id>",
                "<|open|>tools<|sep|>", "<|open|>call tool=", "<|close|>argument<|sep|>", "<ifm|tool_calls>",
                "<｜tool_calls_begin｜>", "<｜GCML｜tool_calls>", "<|tool_call>", "<|python_tag|>",
                "<|START_ACTION|>", "<|action_start|> <|plugin|>", "<|tool_call_start|>", "<|tools_prefix|>",
                "<function name=", "<dots_function_call>", "<ernie:tool_call>", "<iquest_tool_call>",
                "<zyphra_tool_call>", "<|start|>assistant<|channel|>commentary to=functions.",
                "to=get.weather<|channel|>analysis <|constrain|>xml<|message|>",
                "to=get.weather<|message|><atem:function_calls>", "<|message_model|>f<|content_invoke_tool_json|>")) {
            for (String token : List.of(marker, marker.replace("<", "&lt;").replace(">", "&gt;"))) {
                assertBlocked(units(BEFORE + token + AFTER), BEFORE, BlockReason.TOOL_MARKUP);
                var seen = new StringBuilder();
                var stream = guarded(Protocol.CHAT, Set.of(), seen::append);
                var error = assertThrows(BlockedText.class, () -> stream.acceptData(delta(token + AFTER)), marker);
                assertEquals(BlockReason.TOOL_MARKUP, error.reason(), marker);
                assertTrue(seen.isEmpty(), marker);
            }
        }
        assertBlocked(units(BEFORE + "[ lookup(id=7)]"), BEFORE, BlockReason.NAMED_CALL);
        assertBlocked(units("{\"note\":\"\\u005bTOOL_CALLS]\"}"), "", BlockReason.TOOL_MARKUP);
    }

    @Test
    void mixedHistoricalMarkersStopAtTheOpeningTag() {
        for (String end : List.of("<tool_call_end>", "<|tool_call_end|>")) {
            String raw = "<tool_call_begin><tool_call_id>demo</tool_call_id>" + end;
            assertBlocked(units(raw), "", BlockReason.TOOL_MARKUP);
            assertBlocked(List.of(BEFORE + raw + AFTER), BEFORE, BlockReason.TOOL_MARKUP);
            assertEquals(raw, StreamFixtures.pieces(raw).text());
        }
    }

    @Test
    void ordinaryBracketsLinksAndStandaloneControlWordsStayVisible() {
        for (String text : List.of("[lookup]", "[ lookups (x)]", "[TOOLKIT]", "]", "[]", "[1,2]",
                "{\"list\":[{\"ok\":true}],\"v\":\"]\"}", "https://example.invalid/?to=support",
                "to=docs.abc", "<|message_model|>demo", "<|open|>", "&lt;|close|&gt;",
                "<|open|>toolshed", "<|channel|>normal", "to=f<|message|>hello", "结束 t")) {
            var seen = new StringBuilder();
            var stream = guarded(Protocol.CHAT, TOOLS, seen::append);
            for (var part : units(text)) stream.acceptData(delta(part));
            assertEquals(text, end(stream).text());
            assertEquals(text, seen.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"<｜tool▁calls▁begin｜>", "<｜tool▁call▁begin｜>", "<｜tool▁sep｜>",
            "<｜tool▁call▁end｜>", "<｜tool▁calls▁end｜>"})
    void legacyDeepSeekMarkersAreGuardedOnly(String marker) {
        String input = BEFORE + marker + AFTER;
        for (int split = 0; split <= input.length(); split++) {
            assertBlocked(List.of(input.substring(0, split), input.substring(split)), BEFORE, BlockReason.TOOL_MARKUP);
        }
        assertBlocked(units(marker.replace("<", "&lt;").replace(">", "&gt;")), "", BlockReason.TOOL_MARKUP);

        var stream = guarded(Protocol.CHAT, Set.of(), text -> fail("不应回调标记"));
        stream.acceptData(delta(marker.substring(0, marker.length() - 1)));
        assertEquals(BlockReason.TOOL_MARKUP, assertThrows(BlockedText.class,
                () -> stream.acceptData(delta(">"))).reason());

        var compatible = StreamFixtures.pieces(input);
        assertEquals(Kind.TEXT, compatible.kind());
        assertEquals(input, compatible.text());
    }

    @Test
    void similarButUnrelatedMarkerIsReleased() {
        var seen = new StringBuilder();
        var stream = guarded(Protocol.CHAT, TOOLS, seen::append);
        stream.acceptData(delta("前<｜tool▁call"));
        assertEquals("前", seen.toString());
        stream.acceptData(delta("er｜>后"));
        assertEquals("前<｜tool▁caller｜>后", seen.toString());
        assertEquals(Kind.TEXT, end(stream).kind());
    }

    @Test
    void stopsOnOpeningTagWithoutWaitingForArgumentsOrFinish() {
        var seen = new StringBuilder();
        var stream = guarded(Protocol.CHAT, Set.of(), seen::append);
        stream.acceptData(delta("第一句。<<to"));
        assertEquals("第一句。<", seen.toString());
        stream.acceptData(delta("ol_call"));
        var blocked = assertThrows(BlockedText.class, () -> stream.acceptData(delta(">")));
        assertEquals(BlockReason.TOOL_MARKUP, blocked.reason());
        assertEquals("第一句。<", seen.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"`", "```xml\n", "~~~\n", "<example>", "<example type='xml'>"})
    void quotedExamplesAreStillChecked(String container) {
        assertBlocked(units(container + StreamFixtures.CALL), container, BlockReason.TOOL_MARKUP);
    }

    @Test
    void registeredNameRequiresDelimiterEvenAfterChineseText() {
        for (String call : List.of("lookup()", "lookup(id=7)", "lookup.more({})", "lookup{",
                "lookup (id=7)", "lookup.more \t {")) {
            assertBlocked(units("调用" + call + AFTER), "调用", BlockReason.NAMED_CALL);
        }
    }

    @Test
    void jsonIsDecidedBeforeAnyOfItsContentsAreReleased() {
        for (String json : List.of(TOOL, "[" + TOOL + "]", "{\"tool_calls\":[]}",
                "{\"function\":" + TOOL + "}", "{\"log\":[{\"function_call\":{}}]}", "{\"tool_call\":{}}")) {
            assertBlocked(units(BEFORE + json + AFTER), BEFORE, BlockReason.TOOL_JSON);
            var stream = guarded(Protocol.CHAT, Set.of(), text -> fail("unexpected callback"));
            stream.acceptData(delta(json.substring(0, json.length() - 1)));
            var blocked = assertThrows(BlockedText.class, () ->
                    stream.acceptData(delta(json.substring(json.length() - 1) + AFTER)));
            assertEquals(BlockReason.TOOL_JSON, blocked.reason());
        }
        assertBlocked(List.of(BEFORE + "{\"note\":\"<tool_call>"), BEFORE, BlockReason.TOOL_MARKUP);
        assertBlocked(units("{\"note\":\"\\u003ctool_call\\u003e\"}"), "", BlockReason.TOOL_MARKUP);
        assertBlocked(units("{\"note\":\"lookup(id=7)\"}"), "", BlockReason.NAMED_CALL);
    }

    @ParameterizedTest
    @ValueSource(strings = {"<", "<t", "<arg_", "&lt;fun", "<tool_cal", "{\"name\":\"lookup\"",
            "<｜tool▁", "<｜tool▁calls▁beg", "<｜tool▁sep｜"})
    void ambiguousTailFailsOnlyAtNormalEnd(String tail) {
        var seen = new StringBuilder();
        var stream = guarded(Protocol.CHAT, TOOLS, seen::append);
        stream.acceptData(delta(BEFORE + tail));
        assertEquals(BEFORE, seen.toString());
        assertEquals(BlockReason.PARTIAL_MARKUP, assertThrows(BlockedText.class, () -> end(stream)).reason());
        assertEquals(BEFORE, seen.toString());
        assertThrows(IllegalStateException.class, stream::finish);
    }

    @Test
    void normalTextStillStreamsAndKeepsExactJsonAndUnicode() {
        var seen = new StringBuilder();
        var stream = guarded(Protocol.CHAT, TOOLS, seen::append);
        stream.acceptData(delta("您好。<to"));
        assertEquals("您好。", seen.toString());
        String rest = "day> 金额<100。xlookup(1) lookup.more 普通 `示例`🙂 & lookup is a word. "
                + "[{\"name\":\"小明\", \"a\": 1.2300}] lookup";
        for (String piece : units(rest)) stream.acceptData(delta(piece));
        var result = end(stream);
        assertEquals(Kind.TEXT, result.kind());
        assertEquals("您好。<to" + rest, result.text());
        assertEquals(result.text(), seen.toString());
    }

    @Test
    void chatNativeArgumentsAndReasoningStayOutsideGuard() {
        var event = Json.obj();
        var item = event.putArray("choices").addObject().putObject("delta");
        item.put("reasoning_content", "<tool_call>").put("content", "稍等。");
        item.putArray("tool_calls").addObject().put("index", 0).put("type", "function").put("id", "id1")
                .putObject("function").put("name", "lookup").put("arguments", "{\"tag\":\"<arg_key>\"}");
        var seen = new StringBuilder();
        var stream = guarded(Protocol.CHAT, TOOLS, seen::append);
        stream.acceptData(event.toString());
        var result = end(stream);
        assertEquals(Kind.NATIVE, result.kind());
        assertEquals("id1", result.calls().getFirst().id());
        assertEquals("稍等。", seen.toString());
        var disabled = guarded(Protocol.CHAT, Set.of(), ignored -> {});
        disabled.acceptData(event.toString());
        assertEquals(Code.UNLISTED_TOOL, assertThrows(Failure.class, () -> end(disabled)).code());
    }

    @Test
    void mirroredNativeCallsDoNotOverrideTheGuard() {
        String response = """
                {"choices":[{"finish_reason":"tool_calls","message":{"content":"前<function=lookup></function>后",
                "tool_calls":[{"id":"id1","type":"function","function":{"name":"lookup","arguments":"{}"}}]}}]}
                """;
        var normal = new ToolCallStream(Protocol.CHAT, TOOLS, ignored -> {}).readJson(response);
        assertEquals(Kind.NATIVE, normal.kind());
        assertTrue(normal.notices().contains(Notice.MIRRORED_TEXT));
        var seen = new StringBuilder();
        var stream = guarded(Protocol.CHAT, TOOLS, seen::append);
        assertThrows(BlockedText.class, () -> stream.readJson(response));
        assertEquals("前", seen.toString());
        assertThrows(IllegalStateException.class, stream::finish);
    }

    @Test
    void readSseStopsReadingAndLeavesClosingToCaller() throws IOException {
        byte[] bytes = ("data: " + delta(BEFORE + "<function=") + "\n\n").getBytes(StandardCharsets.UTF_8);
        var body = new ByteArrayInputStream(bytes) {
            boolean closed;
            @Override public int read(byte[] buffer, int offset, int length) {
                if (available() == 0) throw new AssertionError("不应继续读取");
                return super.read(buffer, offset, 1);
            }
            @Override public void close() { closed = true; }
        };
        var seen = new StringBuilder();
        var stream = guarded(Protocol.CHAT, TOOLS, seen::append, Limits.DEFAULT);
        assertThrows(BlockedText.class, () -> stream.readSse(body));
        assertFalse(body.closed);
        body.close();
        assertEquals(BEFORE, seen.toString());
        assertThrows(IllegalStateException.class, () -> stream.readSse(body));
    }

    @Test
    void responsesCanSplitOneMarkerAcrossContentBlocks() {
        var seen = new StringBuilder();
        var stream = guarded(Protocol.RESPONSES, TOOLS, seen::append);
        var event = Json.obj().put("type", "response.output_text.delta").put("output_index", 0);
        stream.acceptData(event.put("content_index", 0).put("delta", "已收到。<arg_").toString());
        assertEquals("已收到。", seen.toString());
        var next = event.put("content_index", 1).put("delta", "key>id" + AFTER).toString();
        assertEquals(BlockReason.TOOL_MARKUP, assertThrows(BlockedText.class, () -> stream.acceptData(next)).reason());
        assertEquals("已收到。", seen.toString());
    }

    @Test
    void responsesSnapshotAndCompletedSseUseTheSameGuard() {
        String snapshot = """
                {"status":"completed","output":[{"type":"message","role":"assistant","content":[
                {"type":"output_text","text":"<to"},{"type":"output_text","text":"ol_call>"}]}]}
                """.strip();
        var stream = guarded(Protocol.RESPONSES, TOOLS, text -> fail("unexpected callback"));
        assertThrows(BlockedText.class, () -> stream.readJson(snapshot));
        var event = Json.obj().put("type", "response.completed").set("response", Json.parse(snapshot, Code.PROTOCOL));
        var body = new ByteArrayInputStream(("data: " + event + "\n\n").getBytes(StandardCharsets.UTF_8));
        var second = guarded(Protocol.RESPONSES, TOOLS, text -> fail("unexpected callback"));
        assertThrows(BlockedText.class, () -> second.readSse(body));
    }

    @Test
    void limitsAndProtocolErrorsRemainDistinctFromBlockedText() {
        var limited = guarded(Protocol.CHAT, TOOLS, ignored -> {}, new Limits(1024, 8, 1));
        assertEquals(Code.LIMIT, assertThrows(Failure.class, () -> limited.acceptData(delta(TOOL))).code());
        var broken = guarded(Protocol.CHAT, TOOLS, ignored -> {});
        assertEquals(Code.BAD_ARGUMENTS, assertThrows(Failure.class, () ->
                broken.acceptData(delta("{\"duplicate\":1,\"duplicate\":2}"))).code());
        var interrupted = guarded(Protocol.CHAT, TOOLS, ignored -> {});
        interrupted.acceptData(delta("前<too"));
        assertEquals(Code.INCOMPLETE, assertThrows(Failure.class, interrupted::finish).code());
    }

    @Test
    void blockingDoesNotDiscloseInput() {
        var stream = guarded(Protocol.CHAT, Set.of("privateName"), ignored -> {});
        var error = assertThrows(BlockedText.class, () -> stream.acceptData(delta("privateName(secret)")));
        assertEquals("Blocked text: NAMED_CALL", error.getMessage());
        assertNull(error.getCause());
    }
}
