package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static dev.toolcall.compat.ToolCallStream.*;

/** 只接受一次选择（n=1）。choice.index 与 tool_calls[].index 是两套独立编号。 */
final class ChatFrames {
    private final ToolCallStream stream;
    private final Map<Integer, Slot> slots = new TreeMap<>();
    private final ObjectNode response = Json.obj();
    private final StringBuilder reasoning = new StringBuilder();
    private boolean hasReasoning, done;
    private String reason;

    ChatFrames(ToolCallStream stream) { this.stream = stream; }

    void done() {
        if (done || reason == null) throw fail(Code.INCOMPLETE);
        done = true;
    }

    void delta(ObjectNode event) {
        if (done) throw fail(Code.PROTOCOL);
        for (String field : List.of("id", "model", "service_tier", "system_fingerprint")) {
            String value = Json.consistent(Json.optional(response, field), Json.optional(event, field));
            if (value != null) response.put(field, value);
        }
        if (event.hasNonNull("created")) response.set("created", event.get("created"));
        if (event.path("usage").isObject()) response.set("usage", event.get("usage"));
        var choices = event.path("choices");
        // include_usage 的末帧可以只有 usage，没有 choice。
        if (choices.isArray() && choices.isEmpty() && event.path("usage").isObject()) return;
        if (reason != null) throw fail(Code.PROTOCOL);
        var choice = oneChoice(event);
        var delta = choice.path("delta");
        reason = Json.optional(choice, "finish_reason");
        if (reason != null) checkReason(reason);
        if (reason != null && !choice.hasNonNull("delta")) return;
        checkMessage(delta);
        String piece = Json.optional(delta, "content");
        if (piece != null) stream.text(piece);
        String thought = Json.optional(delta, "reasoning_content");
        if (thought != null) {
            hasReasoning = true;
            reasoning.append(thought);
        }
        if (delta.hasNonNull("tool_calls")) {
            var parts = delta.get("tool_calls");
            if (!parts.isArray()) throw fail(Code.PROTOCOL);
            for (var part : parts) {
                int index = indexOf(part, parts.size());
                if (index >= stream.limits.maxCalls()) throw fail(Code.LIMIT);
                slots.computeIfAbsent(index, i -> new Slot()).append(part);
            }
        }
    }

    private int indexOf(JsonNode part, int count) {
        if (part.hasNonNull("index")) return Json.index(part, "index");
        stream.notices.add(Notice.IMPLICIT_INDEX);
        String id = Json.optional(part, "id");
        if (id != null && !id.isEmpty()) {
            for (var entry : slots.entrySet()) {
                if (id.equals(entry.getValue().id)) return entry.getKey();
            }
        }
        if (count != 1 || slots.size() > 1 || (!slots.isEmpty() && !slots.containsKey(0)))
            throw fail(Code.PROTOCOL);
        return 0;
    }

    private final class Slot {
        private String id, name;
        private final StringBuilder args = new StringBuilder();
        void append(JsonNode part) {
            if (!part.isObject() || (part.hasNonNull("type") && !"function".equals(part.path("type").textValue())))
                throw fail(Code.PROTOCOL);
            String nextId = Json.optional(part, "id");
            if (nextId != null && nextId.isEmpty()) stream.notices.add(Notice.EMPTY_DELTA_ID);
            id = Json.consistent(id, nextId);
            if (!part.hasNonNull("function")) return;
            JsonNode f = part.path("function");
            if (!f.isObject()) throw fail(Code.PROTOCOL);
            String value = Json.optional(f, "name");
            if (value != null && !value.isEmpty()) {
                // 部分兼容网关重复全名，另一些把名称切开。已命中完整名称后禁止换名。
                if (name == null || name.equals(value)) name = value;
                else if (!stream.tools.contains(name) && stream.tools.stream().anyMatch(n -> n.startsWith(name + value)))
                    name += value;
                else throw fail(Code.CONFLICT);
            }
            String delta = Json.optional(f, "arguments");
            if (delta != null) args.append(delta);
            if (args.length() > stream.limits.maxFragmentChars()) throw fail(Code.LIMIT);
        }

        ObjectNode asNode() {
            ObjectNode node = Json.obj().put("id", id).put("type", "function");
            node.putObject("function").put("name", name).put("arguments", args.toString());
            return node;
        }
    }

    ObjectNode finish() {
        if (!done) throw fail(Code.INCOMPLETE);
        response.put("object", "chat.completion");
        var choice = response.putArray("choices").addObject().put("index", 0).put("finish_reason", reason);
        var message = choice.putObject("message").put("role", "assistant");
        if (hasReasoning) message.put("reasoning_content", reasoning.toString());
        if (!slots.isEmpty()) {
            var calls = message.putArray("tool_calls");
            for (var entry : slots.entrySet()) {
                if (calls.size() != entry.getKey()) throw fail(Code.INCOMPLETE);
                calls.add(entry.getValue().asNode());
            }
        }
        return response;
    }

    void normalize(ObjectNode result, List<Call> calls, boolean streamed) {
        var choice = oneChoice(result);
        checkReason(Json.required(choice, "finish_reason"));
        checkMessage(choice.path("message"));
        var message = (ObjectNode) choice.get("message");
        var array = message.path("tool_calls");
        if (message.hasNonNull("tool_calls") && !array.isArray()) throw fail(Code.PROTOCOL);
        for (var item : array) {
            if (!"function".equals(item.path("type").textValue())) throw fail(Code.PROTOCOL);
            var f = item.path("function");
            stream.nativeCall(calls, item.get("id"), f.get("name"), f.get("arguments"));
        }
        if ("tool_calls".equals(choice.path("finish_reason").textValue()) && calls.isEmpty())
            throw fail(Code.INCOMPLETE);
        if (!calls.isEmpty() && "stop".equals(choice.path("finish_reason").textValue())) {
            stream.notices.add(Notice.STOP_WITH_CALLS);
            choice.put("finish_reason", "tool_calls");
        }
        if (!streamed) {
            String content = Json.optional(message, "content");
            if (content != null) stream.text(content);
        }
        String text = stream.finishText();
        if (text.isEmpty() && !calls.isEmpty()) message.putNull("content");
        else message.put("content", text);
        message.put("role", "assistant");
    }

    private static ObjectNode oneChoice(JsonNode event) {
        var choices = event.path("choices");
        if (!choices.isArray() || choices.size() != 1 || !(choices.get(0) instanceof ObjectNode choice)
                || (choice.has("index") && Json.index(choice, "index") != 0)) throw fail(Code.PROTOCOL);
        return choice;
    }

    private static void checkReason(String value) {
        if ("content_filter".equals(value)) throw fail(Code.REFUSAL);
        if (!"tool_calls".equals(value) && !"stop".equals(value)) throw fail(Code.FINISH_REASON);
    }

    private static void checkMessage(JsonNode message) {
        if (!message.isObject() || message.hasNonNull("function_call") ||
                (message.hasNonNull("role") && !"assistant".equals(message.path("role").textValue())))
            throw fail(Code.PROTOCOL);
        if (message.hasNonNull("refusal") && !message.path("refusal").asText().isEmpty()) throw fail(Code.REFUSAL);
    }
}
