package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Map;

import static dev.toolcall.compat.ToolCallStream.*;
import static dev.toolcall.compat.ToolCallStream.Failure.fail;

/** 一个 Responses 输出项在声明、增量、单项终态与整轮快照之间的一致性检查。 */
final class ResponseItem {
    private String itemId;
    private String callId;
    private String name;
    private String type;
    private String encryptedContent;
    private boolean added;
    private boolean done;

    private String initialArguments = "";
    private final StringBuilder arguments = new StringBuilder();
    private boolean argumentsDone;

    private final Map<Integer, TextPart> parts = new HashMap<>();
    private int finalPartCount = -1;

    void identify(JsonNode event) {
        itemId = Json.consistent(itemId, Json.optional(event, "item_id"));
        callId = Json.consistent(callId, Json.optional(event, "call_id"));
    }

    void start(JsonNode item) {
        if (added || done) throw fail(Code.CONFLICT);
        added = true;
        mergeIdentity(item);
        if ("message".equals(type)) checkMessage(item, false);
        if ("function_call".equals(type) && item.hasNonNull("arguments")) {
            initialArguments = Json.required(item, "arguments");
        }
    }

    void finish(JsonNode item) {
        if (done) throw fail(Code.CONFLICT);
        checkSnapshot(item);
        done = true;
    }

    void checkSnapshot(JsonNode item) {
        mergeIdentity(item);
        if ("message".equals(type)) checkMessage(item, true);
        if (item.hasNonNull("status") && !"completed".equals(item.path("status").textValue())) {
            throw fail(Code.INCOMPLETE);
        }
        if ("function_call".equals(type)) checkArguments(Json.required(item, "arguments"));
        for (var entry : parts.entrySet()) {
            TextPart part = entry.getValue();
            if (part.observed == null) continue;
            String text = Json.required(item.path("content").path(entry.getKey()), "text");
            if (!text.contentEquals(part.observed)) throw fail(Code.CONFLICT);
        }
    }

    private void mergeIdentity(JsonNode item) {
        if (!item.isObject()) throw fail(Code.INCOMPLETE);
        itemId = Json.consistent(itemId, Json.optional(item, "id"));
        callId = Json.consistent(callId, Json.optional(item, "call_id"));
        name = Json.consistent(name, Json.optional(item, "name"));
        type = Json.consistent(type, Json.required(item, "type"));
        if ("reasoning".equals(type)) {
            // 方舟可能只在 added 或 done 下发完整密文。这里是快照，不能当作增量累加。
            encryptedContent = Json.consistent(encryptedContent, Json.optional(item, "encrypted_content"));
        }
    }

    void restoreReasoning(JsonNode snapshot) {
        if (encryptedContent == null || !snapshot.path("encrypted_content").asText("").isEmpty()) return;
        // 只向身份可核对的同一推理项回填，不跨项补值。
        if (itemId == null || !itemId.equals(Json.optional(snapshot, "id"))) throw fail(Code.BAD_ID);
        if (!(snapshot instanceof ObjectNode item)) throw fail(Code.PROTOCOL);
        item.put("encrypted_content", encryptedContent);
    }

    void acceptArguments(JsonNode event, boolean isSnapshot, int maxChars) {
        type = Json.consistent(type, "function_call");
        name = Json.consistent(name, Json.optional(event, "name"));
        if (done || argumentsDone) throw fail(Code.PROTOCOL);
        if (isSnapshot) {
            checkArguments(Json.required(event, "arguments"));
        } else {
            arguments.append(Json.required(event, "delta"));
            if (arguments.length() > maxChars) throw fail(Code.LIMIT);
        }
    }

    private void checkArguments(String snapshot) {
        if (!snapshot.startsWith(initialArguments)) throw fail(Code.CONFLICT);
        if (argumentsDone) {
            if (!snapshot.contentEquals(arguments)) throw fail(Code.CONFLICT);
            return;
        }

        // 有的流从头发送增量，有的只发送 added 初始值之后的部分。快照只能与其中一种一致。
        if (!arguments.isEmpty() && !snapshot.contentEquals(arguments)) {
            String suffix = snapshot.substring(initialArguments.length());
            if (!suffix.contentEquals(arguments)) throw fail(Code.CONFLICT);
        }
        arguments.setLength(0);
        arguments.append(snapshot);
        argumentsDone = true;
    }

    void acceptPart(JsonNode event, boolean isSnapshot) {
        type = Json.consistent(type, "message");
        if (done) throw fail(Code.CONFLICT);
        part(Json.index(event, "content_index")).check(event.path("part"), isSnapshot);
    }

    /** 仅 delta 事件有新文字可供展示。done 只核对或补全快照。 */
    String acceptText(JsonNode event, boolean isSnapshot) {
        type = Json.consistent(type, "message");
        int index = Json.index(event, "content_index");
        if (done) throw fail(Code.PROTOCOL);
        TextPart part = part(index);
        if (part.closed) throw fail(Code.PROTOCOL);
        if (isSnapshot) {
            part.finishText(Json.required(event, "text"));
            return null;
        }
        String delta = Json.required(event, "delta");
        part.append(delta);
        return delta;
    }

    private TextPart part(int index) {
        return parts.computeIfAbsent(index, ignored -> new TextPart());
    }

    private void checkMessage(JsonNode item, boolean complete) {
        var content = item.path("content");
        if (!content.isArray()) throw fail(Code.PROTOCOL);
        if (finalPartCount >= 0 && content.size() != finalPartCount) throw fail(Code.CONFLICT);
        if (complete) finalPartCount = content.size();
        for (int i = 0; i < content.size(); i++) {
            part(i).check(content.get(i), complete);
        }
        if (complete) {
            for (var entry : parts.entrySet()) {
                if (entry.getKey() >= content.size() && !entry.getValue().initial.isEmpty()) throw fail(Code.CONFLICT);
            }
        }
    }

    private static final class TextPart {
        private String initial = "";
        private StringBuilder observed;
        private boolean closed;

        void append(String delta) {
            if (observed == null) observed = new StringBuilder();
            observed.append(delta);
        }

        void finishText(String text) {
            if (observed == null || observed.isEmpty()) observed = new StringBuilder(text);
            else if (!text.contentEquals(observed)) throw fail(Code.CONFLICT);
            closed = true;
        }

        void check(JsonNode block, boolean complete) {
            String kind = Json.required(block, "type");
            if ("refusal".equals(kind)) throw fail(Code.REFUSAL);
            if (!"output_text".equals(kind)) throw fail(Code.PROTOCOL);
            String text = Json.required(block, "text");
            if (!complete) {
                if (!text.isEmpty()) initial = Json.consistent(initial.isEmpty() ? null : initial, text);
                return;
            }
            if (!text.startsWith(initial)) throw fail(Code.CONFLICT);
            if (observed != null && !text.contentEquals(observed)) throw fail(Code.CONFLICT);
            observed = new StringBuilder(text);
            closed = true;
        }
    }
}
