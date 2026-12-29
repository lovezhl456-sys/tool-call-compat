package dev.toolcall.compat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.*;

/** 方舟 Chat 和 Responses 的续传字段不能进入正文。所有不透明值均为合成占位符。 */
class ArkStreamTest {
    private static final Set<String> TOOLS = Set.of("lookup");

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void chatKeepsStandaloneOrSplitEncryptedContent(boolean split) throws IOException {
        String first = split ? "opa" : "opaque";
        String next = split ? "que" : "";
        String wire = """
                data: {"choices":[{"delta":{"role":"assistant","reasoning_content":"summary"}}]}

                data: {"choices":[{"delta":{"content":"","reasoning_content":"","encrypted_content":"%s"}}]}

                data: {"choices":[{"delta":{"encrypted_content":"%s","tool_calls":[{"index":0,"id":"A","type":"function","function":{"name":"lookup","arguments":"{"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"}"}}]},"finish_reason":"tool_calls"}]}

                data: {"choices":[],"usage":{"total_tokens":8}}

                data: [DONE]

                """.formatted(first, next);
        var stream = guarded(Protocol.CHAT, TOOLS, text -> fail("不应有正文"));
        var result = stream.readSse(new ByteArrayInputStream(wire.getBytes(StandardCharsets.UTF_8)));
        assertEquals(Kind.NATIVE, result.kind());
        assertEquals(List.of(new Call("A", "lookup", "{}")), result.calls());
        var message = Json.object(result.responseJson(), Code.PROTOCOL).at("/choices/0/message");
        assertEquals("opaque", message.path("encrypted_content").asText());
        assertEquals("summary", message.path("reasoning_content").asText());
        assertTrue(result.text().isEmpty());
        assertFalse(result.toString().contains("opaque"));
    }

    @Test
    void nonStreamingMessageRetainsItsOpaqueFieldAndRejectsAnInvalidType() {
        String body = """
                {"choices":[{"message":{"role":"assistant","content":"ok","encrypted_content":"opaque"},
                             "finish_reason":"stop"}]}
                """;
        var seen = new StringBuilder();
        var result = new ToolCallStream(Protocol.CHAT, TOOLS, seen::append).readJson(body);
        assertEquals("ok", seen.toString());
        assertEquals("opaque", Json.object(result.responseJson(), Code.PROTOCOL)
                .at("/choices/0/message/encrypted_content").asText());
        var invalid = guarded(Protocol.CHAT, TOOLS, text -> fail("不应有正文"));
        assertEquals(Code.PROTOCOL, assertThrows(Failure.class,
                () -> invalid.readJson(body.replace("\"opaque\"", "[]"))).code());
    }

    private static ObjectNode reasoning(String id, String opaque) {
        var item = Json.obj().put("id", id).put("type", "reasoning");
        if (opaque != null) item.put("encrypted_content", opaque);
        return item;
    }

    private static String event(String phase, int index, ObjectNode item) {
        var event = Json.obj().put("type", "response.output_item." + phase).put("output_index", index);
        return event.set("item", item).toString();
    }

    private static String terminal(ObjectNode... items) {
        var event = Json.obj().put("type", "response.completed");
        var output = event.putObject("response").put("status", "completed").putArray("output");
        for (var item : items) output.add(item);
        return event.toString();
    }

    @ParameterizedTest
    @ValueSource(strings = {"added", "done", "terminal", "all"})
    void responsesPreserveOneCopyPerReasoningItem(String phase) {
        var stream = guarded(Protocol.RESPONSES, TOOLS, text -> fail("不应有正文"));
        for (String step : List.of("added", "done")) {
            String value = phase.equals(step) || phase.equals("all") ? "opaque" : null;
            stream.acceptData(event(step, 0, reasoning("r0", value)));
        }
        var call = Json.obj().put("type", "function_call").put("id", "fc_A")
                .put("call_id", "call_A").put("name", "lookup").put("arguments", "{}");
        stream.acceptData(event("added", 1, call.deepCopy().put("arguments", "").put("status", "in_progress")));
        stream.acceptData("""
                {"type":"response.function_call_arguments.done","item_id":"fc_A","output_index":1,"arguments":"{}"}
                """);
        stream.acceptData(event("done", 2, reasoning("r2", "another")));
        String last = phase.equals("terminal") || phase.equals("all") ? "opaque" : null;
        stream.acceptData(terminal(reasoning("r0", last), call, reasoning("r2", "")));
        var result = stream.finish();
        var output = Json.object(result.responseJson(), Code.PROTOCOL).path("output");
        assertEquals("opaque", output.get(0).path("encrypted_content").asText());
        assertFalse(output.get(1).has("encrypted_content"));
        assertEquals("another", output.get(2).path("encrypted_content").asText());
        assertEquals(List.of(new Call("call_A", "lookup", "{}")), result.calls());
        assertFalse(result.toString().contains("opaque"));
    }

    @Test
    void conflictingSnapshotsAndChangedIdentityCannotBeReplayed() {
        for (var last : List.of(reasoning("r", "changed"), reasoning("other", null))) {
            var stream = new ToolCallStream(Protocol.RESPONSES, TOOLS, text -> fail("不应有正文"));
            stream.acceptData(event("added", 0, reasoning("r", "opaque")));
            stream.acceptData(terminal(last));
            var failure = assertThrows(Failure.class, stream::finish);
            assertEquals(Code.CONFLICT, failure.code());
            assertFalse(failure.toString().contains("opaque"));
        }
    }
}
