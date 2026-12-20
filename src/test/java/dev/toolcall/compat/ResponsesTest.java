package dev.toolcall.compat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.*;

class ResponsesTest {
    private final List<String> shown = new ArrayList<>();

    private ToolCallStream stream() {
        return new ToolCallStream(Protocol.RESPONSES, Set.of("lookup"), shown::add);
    }

    private static ObjectNode event(String name, int index) {
        return Json.obj().put("type", "response." + name).put("output_index", index);
    }

    private static ObjectNode call(String id, String arguments) {
        return Json.obj().put("type", "function_call").put("name", "lookup")
                .put("arguments", arguments).put("id", "fc_" + id).put("call_id", "call_" + id);
    }

    private static ObjectNode message(String... texts) {
        var message = Json.obj().put("type", "message").put("role", "assistant").put("id", "msg");
        var content = message.putArray("content");
        for (String text : texts) {
            content.addObject().put("type", "output_text").put("text", text);
        }
        return message;
    }

    private static String completed(ObjectNode... items) {
        var response = Json.obj().put("id", "resp").put("status", "completed");
        var output = response.putArray("output");
        for (var item : items) output.add(item);
        return event("completed", 0).set("response", response).toString();
    }

    private static String textDelta(int part, String text) {
        return event("output_text.delta", 0).put("content_index", part).put("delta", text).toString();
    }

    @Test
    void parallelAndDoneWithoutName() {
        var stream = stream();
        for (int index = 0; index < 2; index++) {
            var item = call(Integer.toString(index), "");
            stream.acceptData(event("output_item.added", index).set("item", item).toString());
        }
        // 先收齐第二项，最终仍按 output_index 排序，回填使用 call_id。
        for (int index = 1; index >= 0; index--) {
            for (String part : List.of("{", "}")) {
                stream.acceptData(event("function_call_arguments.delta", index)
                        .put("item_id", "fc_" + index).put("delta", part).toString());
            }
            stream.acceptData(event("function_call_arguments.done", index)
                    .put("item_id", "fc_" + index).put("arguments", "{}").toString());
            var item = call(Integer.toString(index), "{}");
            stream.acceptData(event("output_item.done", index).set("item", item).toString());
        }
        stream.acceptData(completed(call("0", "{}"), call("1", "{}")));
        var result = stream.finish();
        assertEquals(List.of("call_0", "call_1"), result.calls().stream().map(Call::id).toList());
        assertEquals("{}", result.calls().getFirst().arguments());
    }

    @Test
    void neverDispatchOnDoneAloneOrConflict() {
        String done = event("function_call_arguments.done", 0).put("arguments", "{}").toString();
        var incomplete = stream();
        incomplete.acceptData(done);
        assertEquals(Code.INCOMPLETE, assertThrows(Failure.class, incomplete::finish).code());

        var conflicting = stream();
        conflicting.acceptData(done);
        conflicting.acceptData(completed(call("0", "{\"x\":2}")));
        assertEquals(Code.CONFLICT, assertThrows(Failure.class, conflicting::finish).code());
    }

    @Test
    void reasoningIsOpaqueAndNeverEmitted() {
        var stream = stream();
        String text = "好。" + StreamFixtures.CALL;
        stream.acceptData(event("output_text.delta", 1).put("content_index", 0).put("delta", text).toString());
        assertEquals(List.of("好。"), shown);

        var reasoning = Json.obj().put("type", "reasoning").put("encrypted_content", "opaque");
        stream.acceptData(completed(reasoning, message(text), call("1", "{\"x\":\"甲\"}")));
        var result = stream.finish();
        assertTrue(result.responseJson().contains("opaque"));
        assertFalse(result.responseJson().contains("<tool_call>"));
        assertEquals(Kind.NATIVE, result.kind());
    }

    @Test
    void statusBlockAndItemConflict() {
        for (String state : List.of("failed", "incomplete", "cancelled")) {
            assertThrows(Failure.class, () -> stream().acceptData(event(state, 0).toString()));
        }
        var stream = stream();
        stream.acceptData(event("output_item.done", 0).set("item", message("literal")).toString());
        stream.acceptData(completed(message("rewritten"), call("1", "{}")));
        assertEquals(Code.CONFLICT, assertThrows(Failure.class, stream::finish).code());
    }

    @Test
    void partRefusal() {
        var stream = stream();
        var event = event("content_part.added", 0).put("content_index", 0);
        event.putObject("part").put("type", "refusal");
        assertEquals(Code.REFUSAL, assertThrows(Failure.class, () -> stream.acceptData(event.toString())).code());
    }

    @Test
    void markupAcrossPartsKeepsOnlyTheMatchingTextAndAnnotations() {
        String first = "前<tool_";
        String second = StreamFixtures.CALL.substring("<tool_".length()) + "后";
        var snapshot = message(first, second, "。");
        for (var block : snapshot.path("content")) {
            ((ObjectNode) block).putArray("annotations").add("demo");
        }

        var stream = stream();
        stream.acceptData(textDelta(0, first));
        assertEquals(List.of("前"), shown);
        stream.acceptData(textDelta(1, second));
        stream.acceptData(textDelta(2, "。"));
        stream.acceptData(completed(snapshot));
        var result = stream.finish();
        assertEquals(Kind.REVIEW, result.kind());
        assertEquals(List.of("前", "后", "。"), shown);
        assertEquals(1, result.candidates().size());

        var blocks = Json.object(result.responseJson(), Code.PROTOCOL).at("/output/0/content");
        assertEquals("前", blocks.at("/0/text").asText());
        assertEquals("后", blocks.at("/1/text").asText());
        assertTrue(blocks.at("/0/annotations").isEmpty());
        assertTrue(blocks.at("/1/annotations").isEmpty());
        assertEquals("demo", blocks.at("/2/annotations/0").asText());
    }

    @Test
    void argumentsMayStartAtTheBeginningOrResumeAfterInitialValue() {
        String complete = "{\"id\":7}";
        for (String delta : List.of(complete, "7}")) {
            var stream = stream();
            stream.acceptData(event("output_item.added", 0).set("item", call("1", "{\"id\":")).toString());
            stream.acceptData(event("function_call_arguments.delta", 0).put("delta", delta).toString());
            stream.acceptData(event("function_call_arguments.done", 0).put("arguments", complete).toString());
            stream.acceptData(completed(call("1", complete)));
            assertEquals(complete, stream.finish().calls().getFirst().arguments());
        }
    }

    @Test
    void textAfterPartDoneIsRejected() {
        var stream = stream();
        stream.acceptData(textDelta(0, "可见"));
        stream.acceptData(event("output_text.done", 0).put("content_index", 0).put("text", "可见").toString());
        var error = assertThrows(Failure.class, () -> stream.acceptData(textDelta(0, "迟到")));
        assertEquals(Code.PROTOCOL, error.code());
        assertEquals(List.of("可见"), shown);
    }
}
