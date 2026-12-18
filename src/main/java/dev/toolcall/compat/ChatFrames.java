package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static dev.toolcall.compat.ToolCallStream.*;

/** 只接受一次选择（n=1）。choice.index 与 tool_calls[].index 是两套独立编号。 */
final class ChatFrames implements Frames {
    private final ToolCallStream stream;
    private final Map<Integer, PartialCall> callsByIndex = new TreeMap<>();
    private final ObjectNode response = Json.obj();
    private final StringBuilder reasoning = new StringBuilder();
    private boolean hasReasoning;
    private boolean done;
    private String finishReason;

    ChatFrames(ToolCallStream stream) {
        this.stream = stream;
    }

    @Override
    public void accept(ObjectNode event) {
        if (done) throw fail(Code.PROTOCOL);
        mergeMetadata(event);

        // include_usage 的统计帧可在 finish_reason 之后到达，只有 usage，没有 choice。
        var choices = event.path("choices");
        if (choices.isArray() && choices.isEmpty() && event.path("usage").isObject()) return;
        if (finishReason != null) throw fail(Code.PROTOCOL);

        var choice = oneChoice(event);
        finishReason = Json.optional(choice, "finish_reason");
        if (finishReason != null) {
            checkReason(finishReason);
            if (!choice.hasNonNull("delta")) return;
        }

        var delta = choice.path("delta");
        checkMessage(delta);
        String content = Json.optional(delta, "content");
        if (content != null) stream.text(content);

        String thought = Json.optional(delta, "reasoning_content");
        if (thought != null) {
            hasReasoning = true;
            reasoning.append(thought);
        }
        if (delta.hasNonNull("tool_calls")) appendCalls(delta.get("tool_calls"));
    }

    private void mergeMetadata(ObjectNode event) {
        for (String field : List.of("id", "model", "service_tier", "system_fingerprint")) {
            String value = Json.consistent(Json.optional(response, field), Json.optional(event, field));
            if (value != null) response.put(field, value);
        }
        if (event.hasNonNull("created")) response.set("created", event.get("created"));
        if (event.path("usage").isObject()) response.set("usage", event.get("usage"));
    }

    private void appendCalls(JsonNode fragments) {
        if (!fragments.isArray()) throw fail(Code.PROTOCOL);
        for (JsonNode fragment : fragments) {
            int index = resolveIndex(fragment, fragments.size());
            if (index >= stream.limits.maxCalls()) throw fail(Code.LIMIT);
            callsByIndex.computeIfAbsent(index, ignored -> new PartialCall()).append(fragment);
        }
    }

    private int resolveIndex(JsonNode fragment, int count) {
        if (fragment.hasNonNull("index")) return Json.index(fragment, "index");

        stream.notices.add(Notice.IMPLICIT_INDEX);
        String id = Json.optional(fragment, "id");
        if (id != null && !id.isEmpty()) {
            for (var entry : callsByIndex.entrySet()) {
                if (id.equals(entry.getValue().id)) return entry.getKey();
            }
        }

        // 没有可定位的 ID 时，只接受唯一的第 0 项。
        boolean onlyFirst = callsByIndex.isEmpty() || (callsByIndex.size() == 1 && callsByIndex.containsKey(0));
        if (count != 1 || !onlyFirst) throw fail(Code.PROTOCOL);
        return 0;
    }

    private final class PartialCall {
        private String id;
        private String name;
        private final StringBuilder arguments = new StringBuilder();

        void append(JsonNode fragment) {
            if (!fragment.isObject()) throw fail(Code.PROTOCOL);
            if (fragment.hasNonNull("type") && !"function".equals(fragment.path("type").textValue())) {
                throw fail(Code.PROTOCOL);
            }

            String nextId = Json.optional(fragment, "id");
            if (nextId != null && nextId.isEmpty()) stream.notices.add(Notice.EMPTY_DELTA_ID);
            id = Json.consistent(id, nextId);
            if (!fragment.hasNonNull("function")) return;

            JsonNode function = fragment.get("function");
            if (!function.isObject()) throw fail(Code.PROTOCOL);
            mergeName(Json.optional(function, "name"));
            String delta = Json.optional(function, "arguments");
            if (delta != null) arguments.append(delta);
            if (arguments.length() > stream.limits.maxFragmentChars()) throw fail(Code.LIMIT);
        }

        private void mergeName(String next) {
            if (next == null || next.isEmpty() || next.equals(name)) return;
            if (name == null) {
                name = next;
                return;
            }

            // 兼容分片名称。已命中完整名称后，即使另一个工具以此开头也不能换名。
            String combined = name + next;
            if (stream.tools.contains(name) || stream.tools.stream().noneMatch(n -> n.startsWith(combined))) {
                throw fail(Code.CONFLICT);
            }
            name = combined;
        }

        ObjectNode asNode() {
            ObjectNode node = Json.obj().put("id", id).put("type", "function");
            node.putObject("function").put("name", name).put("arguments", arguments.toString());
            return node;
        }
    }

    @Override
    public void onDoneMarker() {
        if (done || finishReason == null) throw fail(Code.INCOMPLETE);
        done = true;
    }

    @Override
    public boolean complete() {
        return done;
    }

    @Override
    public ObjectNode finish() {
        if (!done) throw fail(Code.INCOMPLETE);
        response.put("object", "chat.completion");
        var choice = response.putArray("choices").addObject().put("index", 0).put("finish_reason", finishReason);
        var message = choice.putObject("message").put("role", "assistant");
        if (hasReasoning) message.put("reasoning_content", reasoning.toString());
        if (!callsByIndex.isEmpty()) {
            var calls = message.putArray("tool_calls");
            for (var entry : callsByIndex.entrySet()) {
                if (calls.size() != entry.getKey()) throw fail(Code.INCOMPLETE);
                calls.add(entry.getValue().asNode());
            }
        }
        return response;
    }

    @Override
    public void normalize(ObjectNode result, List<Call> calls, boolean streamed) {
        var choice = oneChoice(result);
        String reason = Json.required(choice, "finish_reason");
        checkReason(reason);
        checkMessage(choice.path("message"));
        var message = (ObjectNode) choice.get("message");
        collectNativeCalls(message, calls);

        if ("tool_calls".equals(reason) && calls.isEmpty()) throw fail(Code.INCOMPLETE);
        if ("stop".equals(reason) && !calls.isEmpty()) {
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

    private void collectNativeCalls(ObjectNode message, List<Call> calls) {
        if (!message.hasNonNull("tool_calls")) return;
        JsonNode array = message.get("tool_calls");
        if (!array.isArray()) throw fail(Code.PROTOCOL);
        for (var item : array) {
            if (!"function".equals(item.path("type").textValue())) throw fail(Code.PROTOCOL);
            var function = item.path("function");
            stream.addNativeCall(calls, item.get("id"), function.get("name"), function.get("arguments"));
        }
    }

    private static ObjectNode oneChoice(JsonNode event) {
        var choices = event.path("choices");
        if (!choices.isArray() || choices.size() != 1 || !(choices.get(0) instanceof ObjectNode choice)) {
            throw fail(Code.PROTOCOL);
        }
        if (choice.has("index") && Json.index(choice, "index") != 0) throw fail(Code.PROTOCOL);
        return choice;
    }

    private static void checkReason(String value) {
        if ("content_filter".equals(value)) throw fail(Code.REFUSAL);
        if (!"tool_calls".equals(value) && !"stop".equals(value)) throw fail(Code.FINISH_REASON);
    }

    private static void checkMessage(JsonNode message) {
        if (!message.isObject() || message.hasNonNull("function_call")) throw fail(Code.PROTOCOL);
        if (message.hasNonNull("role") && !"assistant".equals(message.path("role").textValue())) {
            throw fail(Code.PROTOCOL);
        }
        if (message.hasNonNull("refusal") && !message.path("refusal").asText().isEmpty()) throw fail(Code.REFUSAL);
    }
}
