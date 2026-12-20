package dev.toolcall.compat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static dev.toolcall.compat.StreamFixtures.*;
import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.*;

class FencedExamplesTest {
    private static final Set<String> TOOLS = Set.of("lookup");
    private static final String BODY = "{\"name\":\"lookup\",\"arguments\":{\"city\":\"北京\"}}";
    private static final String DEMO = "示例：\n```json\n" + BODY + "\n```";

    private static ObjectNode response(Protocol protocol, String text) {
        var root = Json.obj();
        if (protocol == Protocol.CHAT) {
            root.putArray("choices").addObject().put("finish_reason", "stop").putObject("message")
                    .put("role", "assistant").put("content", text);
        } else {
            root.put("status", "completed").putArray("output").addObject().put("type", "message")
                    .put("role", "assistant").putArray("content").addObject().put("type", "output_text").put("text", text);
        }
        return root;
    }

    @Test
    void onlyExplicitStrictModeBeforeInputCanOptIn() {
        var compat = new ToolCallStream(Protocol.CHAT, TOOLS, ignored -> {});
        assertThrows(IllegalStateException.class, compat::allowFencedExamples);
        var strict = guarded(Protocol.CHAT, TOOLS, ignored -> {});
        strict.acceptData(delta("示例"));
        assertThrows(IllegalStateException.class, strict::allowFencedExamples);
        assertThrows(BlockedText.class, () -> strict.acceptData(delta(DEMO)));
        var raw = response(Protocol.CHAT, DEMO).toString();
        assertThrows(BlockedText.class, () -> guarded(Protocol.CHAT, Set.of(), ignored -> {}).readJson(raw));
        assertEquals(DEMO, compat.readJson(raw).text());
    }

    @Test
    void pureTextWithExamplesRoundTripsAndIsEmittedOnlyOnce() {
        var examples = List.of(DEMO, "The syntax is:\r\n   ~~~~xml\r\n" + CALL + "\r\n  ~~~~~\r\nDone.",
                "代码如下\n```python\ndef score(n):\n    return {\"score\": n}\n```\n结束",
                "公式\n```\n=ArrayFormula({\"Date\",\"Name\"})\n```",
                "```json\n{\"operator\":\"<\"}\n```\n```\n[ ] 演示列表\n```",
                "`tool_calls` 是字段名，`{\"all\":[…]}` 是占位示例，`=IF(A1,{\"x\",\"y\"})` 是公式。",
                "```JSON\n{\"city\":\"北京\"}\n```\n\n" + DEMO + "\n已展示🙂");
        for (var text : examples) {
            for (var protocol : Protocol.values()) {
                var raw = response(protocol, text).toString();
                var visible = new ArrayList<String>();
                var result = guarded(protocol, Set.of(), visible::add).allowFencedExamples().readJson(raw);
                assertEquals(Kind.TEXT, result.kind());
                assertTrue(result.candidates().isEmpty());
                assertTrue(result.calls().isEmpty());
                assertEquals(text, result.text());
                assertEquals(List.of(text), visible);
                assertEquals(raw, result.responseJson());
            }
            for (int i = 0; i <= text.length(); i++) {
                var visible = new ArrayList<String>();
                var stream = guarded(Protocol.CHAT, TOOLS, visible::add).allowFencedExamples();
                stream.acceptData(delta(text.substring(0, i)));
                stream.acceptData(delta(text.substring(i)));
                assertTrue(visible.isEmpty());
                assertEquals(text, end(stream).text());
                assertEquals(List.of(text), visible);
            }
        }
    }

    @Test
    void incompleteInputNeverEmitsEvenTheCompletedFence() throws IOException {
        var stream = guarded(Protocol.CHAT, Set.of(), text -> fail("unexpected callback")).allowFencedExamples();
        var data = "data: " + delta(DEMO) + "\n\n";
        var body = new ByteArrayInputStream(data.getBytes(StandardCharsets.UTF_8));
        assertEquals(Code.INCOMPLETE, assertThrows(Failure.class, () -> stream.readSse(body)).code());
        var good = data + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
        var visible = new ArrayList<String>();
        var result = guarded(Protocol.CHAT, TOOLS, visible::add).allowFencedExamples().readSse(
                new ByteArrayInputStream(good.getBytes(StandardCharsets.UTF_8)));
        assertEquals(DEMO, result.text());
        assertEquals(List.of(DEMO), visible);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\n<tool_call>", "\nlookup({})", "\n<tool_", "\n{\"tool_calls\":[]}", "\n```xml\n<tool_call>\n```",
            "\n```\n<arg_key>\n```", "\n```js\nsend({\"name\":\"x\",\"arguments\":v})\n```",
            "\n```\n{\"note\":\"\\u003ctool_call>\"}\n```", "\n```\n<｜DSML｜tool_calls>\n```",
            "\n```python\nx = '\\u003ctool_call>'\n```", "\n```\n<tool_call>\n{}", "<tool_call>",
            "\n```json\n{\"name\":\"a\",\"arguments\":{},\"extra\":1}\n```",
            "\n示例：\n```\n{\"name\":\"a\",\"arguments\":{\"name\":\"a\",\"arguments\":{}}}\n```",
            "\n`{\"name\":\"x\",\"arguments\":{}}`", "\n`<tool_call>`", "\n`lookup({})`",
            "\n```\n[ {\"tool_calls\":[]} ]\n```"
    })
    void additionalCallsOrIncompleteExamplesSuppressTheWholeTurn(String tail) {
        var raw = DEMO + tail;
        for (var protocol : Protocol.values()) {
            var stream = guarded(protocol, TOOLS, text -> fail("unexpected callback")).allowFencedExamples();
            assertThrows(BlockedText.class, () -> stream.readJson(response(protocol, raw).toString()));
        }
        var stream = guarded(Protocol.CHAT, TOOLS, text -> fail("unexpected callback")).allowFencedExamples();
        raw.chars().forEach(c -> stream.acceptData(delta(Character.toString(c))));
        assertThrows(BlockedText.class, () -> end(stream));
    }

    @Test
    void malformedJsonInsideFenceDoesNotFallBackToPlainCode() {
        for (var body : List.of(BODY + " trailing", BODY + BODY, "{\"name\":\"a\",\"name\":\"b\",\"arguments\":{}}",
                "<tool_call>{</tool_call>", "{\"name\":\"x\"")) {
            var stream = guarded(Protocol.CHAT, Set.of(), text -> fail("unexpected callback")).allowFencedExamples();
            var envelope = response(Protocol.CHAT, DEMO.replace(BODY, body));
            assertEquals(Code.BAD_ARGUMENTS, assertThrows(Failure.class, () -> stream.readJson(envelope.toString())).code());
        }
    }

    @Test
    void rawOrUnintroducedFencesCannotAuthorizeACall() {
        for (var raw : List.of(DEMO.substring(DEMO.indexOf("```")), "说明\n```\n" + CALL + "\n```",
                "`" + CALL + "`", "示例：\n" + BODY, CALL + "\n" + DEMO, "示例：\n```\n" + CALL,
                "示例：\n```\n" + CALL + "\n~~~", "示例：\n```<tool_call>\ntext\n```")) {
            var stream = guarded(Protocol.CHAT, TOOLS, text -> fail("unexpected callback")).allowFencedExamples();
            assertThrows(BlockedText.class, () -> stream.readJson(response(Protocol.CHAT, raw).toString()));
        }
    }

    @Test
    void rawNativeRequestsAndMixedOutputAreRejectedBeforeDelivery() {
        for (var text : List.of("", "普通正文", DEMO)) {
            for (var protocol : Protocol.values()) {
                var raw = response(protocol, text);
                if (protocol == Protocol.CHAT) {
                    var message = (ObjectNode) raw.at("/choices/0/message");
                    message.putArray("tool_calls").addObject().put("id", "a").put("type", "function")
                            .putObject("function").put("name", "lookup").put("arguments", "{}");
                } else {
                    raw.withArray("output").addObject().put("type", "function_call")
                            .put("call_id", "a").put("name", "lookup").put("arguments", "{}");
                }
                var stream = guarded(protocol, TOOLS, ignored -> fail("unexpected callback")).allowFencedExamples();
                assertEquals(Code.CONFLICT, assertThrows(Failure.class, () -> stream.readJson(raw.toString())).code());
            }
        }
    }

    @Test
    void delayedToolCallOrConflictingSnapshotCannotCommitAnExample() {
        var chat = guarded(Protocol.CHAT, TOOLS, ignored -> fail("unexpected callback")).allowFencedExamples();
        chat.acceptData(delta(DEMO));
        chat.acceptData("""
                {"choices":[{"delta":{"tool_calls":[{"index":0,"type":"function","id":"a",
                  "function":{"name":"lookup","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}
                """);
        chat.acceptData("[DONE]");
        assertEquals(Code.CONFLICT, assertThrows(Failure.class, chat::finish).code());
        var responses = guarded(Protocol.RESPONSES, TOOLS, ignored -> fail("unexpected callback")).allowFencedExamples();
        responses.acceptData(Json.obj().put("type", "response.output_text.delta").put("output_index", 0)
                .put("content_index", 0).put("delta", DEMO).toString());
        assertEquals(Code.CONFLICT, assertThrows(Failure.class, () ->
                StreamFixtures.completeResponse(responses, DEMO + CALL)).code());
    }

    @Test
    void oversizedExamplesRespectTheFragmentLimit() {
        var stream = guarded(Protocol.CHAT, TOOLS, ignored -> fail("unexpected callback"),
                new Limits(2048, 20, 1)).allowFencedExamples();
        assertEquals(Code.LIMIT, assertThrows(Failure.class,
                () -> stream.readJson(response(Protocol.CHAT, DEMO).toString())).code());
    }
}
