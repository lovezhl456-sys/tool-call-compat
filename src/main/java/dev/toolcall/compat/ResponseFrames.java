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
import static dev.toolcall.compat.ToolCallStream.Failure.fail;

/** Responses 按 output_index 分组。只有整轮 completed 才能提交，单项 done 只提供核对依据。 */
final class ResponseFrames implements ProtocolFrames {
    private final CallContext context;
    private final ContentFilter content;
    private final Map<Integer, ResponseItem> items = new HashMap<>();
    private final StringBuilder streamedText = new StringBuilder();
    private ObjectNode result;
    private String responseId;
    private long lastSequence = -1;

    ResponseFrames(CallContext context, ContentFilter content) {
        this.context = context;
        this.content = content;
    }

    @Override
    public void accept(ObjectNode event) {
        if (complete()) throw fail(Code.PROTOCOL);
        String type = Json.required(event, "type");
        checkEnvelope(event);

        switch (type) {
            case "response.incomplete" -> throw fail(Code.FINISH_REASON);
            case "error", "response.failed", "response.cancelled" -> throw fail(Code.UPSTREAM);
            case "response.refusal.delta", "response.refusal.done" -> throw fail(Code.REFUSAL);
            case "response.completed" -> {
                if (!(event.get("response") instanceof ObjectNode snapshot)) throw fail(Code.PROTOCOL);
                result = snapshot;
            }
            case "response.output_item.added" -> item(event).start(event.path("item"));
            case "response.output_item.done" -> item(event).finish(event.path("item"));
            case "response.function_call_arguments.delta", "response.function_call_arguments.done" ->
                    item(event).acceptArguments(event, type.endsWith(".done"), context.limits.maxFragmentChars());
            case "response.content_part.added", "response.content_part.done" ->
                    item(event).acceptPart(event, type.endsWith(".done"));
            case "response.output_text.delta", "response.output_text.done" -> {
                String delta = item(event).acceptText(event, type.endsWith(".done"));
                if (delta != null) {
                    streamedText.append(delta);
                    content.accept(delta);
                }
            }
            // 推理、注释和统计均不进入正文。续传使用最终快照。
            default -> { }
        }
    }

    private void checkEnvelope(ObjectNode event) {
        if (event.has("sequence_number")) {
            long sequence = Json.index(event, "sequence_number");
            if (sequence <= lastSequence) throw fail(Code.PROTOCOL);
            lastSequence = sequence;
        }
        responseId = Json.consistent(responseId, Json.optional(event, "response_id"));
        if (event.has("response")) {
            responseId = Json.consistent(responseId, Json.optional(event.get("response"), "id"));
        }
    }

    private ResponseItem item(JsonNode event) {
        int index = Json.index(event, "output_index");
        var item = items.computeIfAbsent(index, ignored -> new ResponseItem());
        item.identify(event);
        return item;
    }

    @Override
    public void onDoneMarker() {
        // 兼容附加 [DONE] 的网关。它本身不能替代 response.completed。
        if (!complete()) throw fail(Code.INCOMPLETE);
    }

    @Override
    public boolean complete() {
        return result != null;
    }

    @Override
    public ObjectNode finish() {
        if (!complete()) throw fail(Code.INCOMPLETE);
        return result;
    }

    @Override
    public void normalize(ObjectNode response, List<Call> calls, boolean streamed) {
        if (response.hasNonNull("error")) throw fail(Code.UPSTREAM);
        if (!"completed".equals(Json.required(response, "status"))) throw fail(Code.FINISH_REASON);
        JsonNode output = response.path("output");
        if (!output.isArray()) throw fail(Code.PROTOCOL);
        if (streamed && items.keySet().stream().anyMatch(i -> i >= output.size())) throw fail(Code.INCOMPLETE);

        var rawText = new StringBuilder();
        var textBlocks = new ArrayList<ObjectNode>();
        var itemIds = new HashSet<String>();
        for (int i = 0; i < output.size(); i++) {
            JsonNode item = output.get(i);
            ResponseItem observed = items.get(i);
            if (observed != null) observed.checkSnapshot(item);
            checkIdentityAndStatus(item, itemIds);
            switch (Json.required(item, "type")) {
                case "reasoning" -> {
                    if (observed != null) observed.restoreReasoning(item);
                }
                case "function_call" ->
                        context.addNativeCall(calls, item.get("call_id"), item.get("name"), item.get("arguments"));
                case "message" -> collectText(item, textBlocks, rawText);
                default -> throw fail(Code.PROTOCOL);
            }
        }

        // 兼容只有最终快照的服务。已发出的增量与最终正文必须一致。
        String text = rawText.toString();
        if (streamedText.isEmpty()) content.accept(text);
        else if (!text.contentEquals(streamedText)) throw fail(Code.CONFLICT);
        if (!content.finish().equals(text)) cleanTextBlocks(textBlocks);
    }

    private static void checkIdentityAndStatus(JsonNode item, Set<String> seen) {
        String id = Json.optional(item, "id");
        if (id != null && (id.isBlank() || !seen.add(id))) throw fail(Code.BAD_ID);
        if (item.hasNonNull("status") && !"completed".equals(item.path("status").textValue())) {
            throw fail(Code.INCOMPLETE);
        }
    }

    private static void collectText(JsonNode message, List<ObjectNode> blocks, StringBuilder rawText) {
        if (!"assistant".equals(message.path("role").textValue()) || !message.path("content").isArray()) {
            throw fail(Code.PROTOCOL);
        }
        for (var block : message.path("content")) {
            if ("refusal".equals(block.path("type").textValue())) throw fail(Code.REFUSAL);
            if (!"output_text".equals(block.path("type").textValue())) throw fail(Code.PROTOCOL);
            blocks.add((ObjectNode) block);
            rawText.append(Json.required(block, "text"));
        }
    }

    private void cleanTextBlocks(List<ObjectNode> blocks) {
        // 偏移基于原文。仅移除命中的区间及失效的注释，保留其他输出项和它们的顺序。
        int offset = 0;
        for (ObjectNode block : blocks) {
            String original = block.path("text").textValue();
            int end = offset + original.length();
            String cleaned = content.cleanRange(offset, end);
            if (!cleaned.equals(original)) {
                block.put("text", cleaned);
                block.putArray("annotations");
            }
            offset = end;
        }
    }
}
