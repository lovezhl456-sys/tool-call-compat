package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.toolcall.compat.ToolCallStream.*;

/** Responses 的 added、delta、done、completed 分别表示声明、增量、单项快照和整轮快照。 */
final class ResponseFrames {
    private final ToolCallStream stream;
    private final Map<Integer, Item> items = new HashMap<>();
    private final StringBuilder projected = new StringBuilder();
    private ObjectNode result;
    private String responseId;
    private long lastSequence = -1;

    ResponseFrames(ToolCallStream stream) { this.stream = stream; }

    boolean completed() { return result != null; }

    void delta(ObjectNode event) {
        if (completed()) throw fail(Code.PROTOCOL);
        String type = Json.required(event, "type");
        if (event.has("sequence_number")) {
            long sequence = Json.index(event, "sequence_number");
            if (sequence <= lastSequence) throw fail(Code.PROTOCOL);
            lastSequence = sequence;
        }
        responseId = Json.consistent(responseId, Json.optional(event, "response_id"));
        if (event.has("response"))
            responseId = Json.consistent(responseId, Json.optional(event.get("response"), "id"));
        switch (type) {
            case "response.incomplete" -> throw fail(Code.FINISH_REASON);
            case "error", "response.failed", "response.cancelled" -> throw fail(Code.UPSTREAM);
            case "response.refusal.delta", "response.refusal.done" -> throw fail(Code.REFUSAL);
            case "response.completed" -> {
                if (!(event.get("response") instanceof ObjectNode snapshot)) throw fail(Code.PROTOCOL);
                result = snapshot;
            }
            case "response.output_item.added", "response.output_item.done" -> {
                Item item = item(event);
                JsonNode data = event.path("item");
                if (type.endsWith(".added")) {
                    if (item.added || item.done) throw fail(Code.CONFLICT);
                    item.added = true;
                    item.check(data, false);
                } else {
                    if (item.done) throw fail(Code.CONFLICT);
                    item.check(data, true);
                    item.done = true;
                }
            }
            case "response.function_call_arguments.delta", "response.function_call_arguments.done" -> {
                Item item = item(event);
                item.type = Json.consistent(item.type, "function_call");
                item.name = Json.consistent(item.name, Json.optional(event, "name"));
                if (item.done || item.argumentsDone) throw fail(Code.PROTOCOL);
                if (type.endsWith(".delta")) {
                    item.arguments.append(Json.required(event, "delta"));
                    if (item.arguments.length() > stream.limits.maxFragmentChars()) throw fail(Code.LIMIT);
                } else item.snapshot(Json.required(event, "arguments"));
            }
            case "response.content_part.added", "response.content_part.done" -> {
                Item item = item(event);
                item.type = Json.consistent(item.type, "message");
                if (item.done) throw fail(Code.CONFLICT);
                item.part(Json.index(event, "content_index"), event.path("part"), type.endsWith(".done"));
            }
            case "response.output_text.delta", "response.output_text.done" -> {
                Item item = item(event);
                item.type = Json.consistent(item.type, "message");
                int part = Json.index(event, "content_index");
                if (item.done || item.closed.contains(part)) throw fail(Code.PROTOCOL);
                var content = item.parts.computeIfAbsent(part, i -> new StringBuilder());
                if (type.endsWith(".delta")) {
                    String delta = Json.required(event, "delta");
                    content.append(delta);
                    projected.append(delta);
                    stream.text(delta);
                } else {
                    String text = Json.required(event, "text");
                    if (!content.isEmpty() && !text.contentEquals(content)) throw fail(Code.CONFLICT);
                    if (content.isEmpty()) content.append(text);
                    item.closed.add(part);
                }
            }
            // 推理、注释与统计均不进入正文，续传使用最终快照。
            default -> { }
        }
    }

    private Item item(JsonNode event) {
        var item = items.computeIfAbsent(Json.index(event, "output_index"), i -> new Item());
        item.id = Json.consistent(item.id, Json.optional(event, "item_id"));
        item.callId = Json.consistent(item.callId, Json.optional(event, "call_id"));
        return item;
    }

    private static final class Item {
        String id, callId, name, type, initialArguments = "";
        int finalPartCount = -1;
        final Map<Integer, String> initialText = new HashMap<>();
        boolean added, done, argumentsDone;
        final StringBuilder arguments = new StringBuilder();
        final Map<Integer, StringBuilder> parts = new HashMap<>();
        final Set<Integer> closed = new HashSet<>();

        void snapshot(String s) {
            if (!s.startsWith(initialArguments)) throw fail(Code.CONFLICT);
            if (!s.contentEquals(arguments) && (argumentsDone || (!arguments.isEmpty()
                    && !s.substring(initialArguments.length()).contentEquals(arguments)))) throw fail(Code.CONFLICT);
            arguments.setLength(0);
            arguments.append(s);
            argumentsDone = true;
        }

        void part(int index, JsonNode block, boolean complete) {
            String kind = Json.required(block, "type");
            if ("refusal".equals(kind)) throw fail(Code.REFUSAL);
            if (!"output_text".equals(kind)) throw fail(Code.PROTOCOL);
            String text = Json.required(block, "text");
            if (!complete) {
                if (!text.isEmpty()) initialText.merge(index, text, Json::consistent);
                return;
            }
            if (!text.startsWith(initialText.getOrDefault(index, ""))) throw fail(Code.CONFLICT);
            var observed = parts.get(index);
            if (observed != null && !text.contentEquals(observed)) throw fail(Code.CONFLICT);
            parts.put(index, new StringBuilder(text));
            closed.add(index);
        }

        void check(JsonNode value, boolean complete) {
            if (!value.isObject()) throw fail(Code.INCOMPLETE);
            id = Json.consistent(id, Json.optional(value, "id"));
            callId = Json.consistent(callId, Json.optional(value, "call_id"));
            name = Json.consistent(name, Json.optional(value, "name"));
            type = Json.consistent(type, Json.required(value, "type"));
            if ("message".equals(type)) {
                var content = value.path("content");
                if (!content.isArray()) throw fail(Code.PROTOCOL);
                if (finalPartCount >= 0 && content.size() != finalPartCount) throw fail(Code.CONFLICT);
                if (complete) finalPartCount = content.size();
                for (int i = 0; i < content.size(); i++) part(i, content.get(i), complete);
                if (complete && initialText.keySet().stream().anyMatch(i -> i >= content.size())) throw fail(Code.CONFLICT);
            }
            if (!complete) {
                if ("function_call".equals(type) && value.hasNonNull("arguments"))
                    initialArguments = Json.required(value, "arguments");
                return;
            }
            if (value.hasNonNull("status") && !"completed".equals(value.path("status").textValue()))
                throw fail(Code.INCOMPLETE);
            if ("function_call".equals(type)) snapshot(Json.required(value, "arguments"));
            for (var part : parts.entrySet()) {
                String text = Json.required(value.path("content").path(part.getKey()), "text");
                if (!text.contentEquals(part.getValue())) throw fail(Code.CONFLICT);
            }
        }
    }

    ObjectNode finish() {
        if (!completed()) throw fail(Code.INCOMPLETE);
        return result;
    }

    void normalize(ObjectNode response, List<Call> calls, boolean streamed) {
        if (response.hasNonNull("error")) throw fail(Code.UPSTREAM);
        if (!"completed".equals(Json.required(response, "status"))) throw fail(Code.FINISH_REASON);
        var output = response.path("output");
        if (!output.isArray()) throw fail(Code.PROTOCOL);
        if (streamed && items.keySet().stream().anyMatch(i -> i >= output.size())) throw fail(Code.INCOMPLETE);
        var raw = new StringBuilder();
        var blocks = new ArrayList<ObjectNode>();
        var ids = new HashSet<String>();
        for (int i = 0; i < output.size(); ++i) {
            var item = output.get(i);
            Item expected = items.get(i);
            if (expected != null) expected.check(item, true);
            String id = Json.optional(item, "id");
            if (id != null && (id.isBlank() || !ids.add(id))) throw fail(Code.BAD_ID);
            if (item.hasNonNull("status") && !"completed".equals(item.path("status").textValue()))
                throw fail(Code.INCOMPLETE);
            switch (Json.required(item, "type")) {
                case "reasoning" -> { }
                case "function_call" -> stream.nativeCall(calls, item.get("call_id"), item.get("name"), item.get("arguments"));
                case "message" -> {
                    if (!"assistant".equals(item.path("role").textValue()) || !item.path("content").isArray())
                        throw fail(Code.PROTOCOL);
                    for (var block : item.path("content")) {
                        if ("refusal".equals(block.path("type").textValue())) throw fail(Code.REFUSAL);
                        if (!"output_text".equals(block.path("type").textValue())) throw fail(Code.PROTOCOL);
                        blocks.add((ObjectNode) block);
                        raw.append(Json.required(block, "text"));
                    }
                }
                default -> throw fail(Code.PROTOCOL);
            }
        }
        // 允许只返回最终快照的服务，但拒绝已经展示的增量与最终快照相互矛盾。
        if (projected.isEmpty()) stream.text(raw.toString());
        else if (!raw.toString().contentEquals(projected)) throw fail(Code.CONFLICT);
        String clean = stream.finishText();
        if (!clean.contentEquals(raw)) {
            // 只修改受影响的文本块，保留 reasoning 和 function_call 项的顺序与标识。
            int offset = 0;
            for (ObjectNode block : blocks) {
                int end = offset + block.path("text").textValue().length();
                String replaced = stream.cleanRange(offset, end);
                if (!replaced.equals(block.path("text").textValue())) {
                    block.put("text", replaced);
                    block.putArray("annotations");
                }
                offset = end;
            }
        }
    }
}
