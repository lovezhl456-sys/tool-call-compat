package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static dev.toolcall.compat.ToolCallStream.*;
import static dev.toolcall.compat.ToolCallStream.Failure.fail;

/** 只接受一次选择（n=1）。choice.index 与 tool_calls[].index 是两套独立编号。 */
final class ChatFrames implements ProtocolFrames {
    private final CallContext context;
    final ChatContent content;
    private final Map<Integer, PartialCall> callsByIndex = new TreeMap<>();
    private final ObjectNode response = Json.obj();
    private boolean done;
    private String finishReason;

    ChatFrames(CallContext context, ContentFilter content) {
        this.context = context;
        this.content = new ChatContent(content);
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
        content.accept(delta);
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
        var indices = fragments.size() > 1 ? new HashSet<Integer>() : null;
        for (JsonNode fragment : fragments) {
            int index = resolveIndex(fragment, fragments.size());
            if (index >= context.limits.maxCalls()) throw fail(Code.LIMIT);
            // 跨事件续写同一调用很常见。同一事件内重复槽位时保留原合并结果，另行提示宿主。
            if (indices != null && !indices.add(index)) context.note(Notice.DUPLICATE_DELTA_INDEX);
            callsByIndex.computeIfAbsent(index, ignored -> new PartialCall()).append(fragment);
        }
    }

    private int resolveIndex(JsonNode fragment, int count) {
        if (fragment.hasNonNull("index")) return Json.index(fragment, "index");

        context.note(Notice.IMPLICIT_INDEX);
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
        private final ChatToolName name = new ChatToolName(context.tools);
        private final StringBuilder arguments = new StringBuilder();

        void append(JsonNode fragment) {
            if (!fragment.isObject()) throw fail(Code.PROTOCOL);
            if (fragment.hasNonNull("type") && !"function".equals(fragment.path("type").textValue())) {
                throw fail(Code.PROTOCOL);
            }

            String nextId = Json.optional(fragment, "id");
            if (nextId != null && nextId.isEmpty()) context.note(Notice.EMPTY_DELTA_ID);
            id = Json.consistent(id, nextId);
            if (!fragment.hasNonNull("function")) return;

            JsonNode function = fragment.get("function");
            if (!function.isObject()) throw fail(Code.PROTOCOL);
            name.append(Json.optional(function, "name"));
            String delta = Json.optional(function, "arguments");
            if (delta != null) arguments.append(delta);
            if (arguments.length() > context.limits.maxFragmentChars()) throw fail(Code.LIMIT);
        }

        ObjectNode asNode() {
            ObjectNode node = Json.obj().put("id", id).put("type", "function");
            node.putObject("function").put("name", name.finish()).put("arguments", arguments.toString());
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
            context.note(Notice.STOP_WITH_CALLS);
            choice.put("finish_reason", "tool_calls");
        }

        if (!streamed) content.accept(message);
        String text = content.finish(message);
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
            context.addNativeCall(calls, item.get("id"), function.get("name"), function.get("arguments"));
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
