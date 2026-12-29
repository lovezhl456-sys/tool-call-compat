package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import static dev.toolcall.compat.ToolCallStream.Code;
import static dev.toolcall.compat.ToolCallStream.Failure.fail;

/** 只向正文过滤器交付可见增量，推理和不透明的续传字段留在 assistant 消息中。 */
final class ChatContent {
    private enum ThinkTag {
        STANDARD("<think>", "</think>"),
        SEED("<seed:think>", "</seed:think>");

        final String open;
        final String close;

        ThinkTag(String open, String close) {
            this.open = open;
            this.close = close;
        }
    }

    private final ContentFilter output;
    private final StringBuilder reasoning = new StringBuilder();
    private final StringBuilder encryptedContent = new StringBuilder();
    private boolean hasReasoning;
    private ThinkTag tag;
    private StringBuilder leading;
    private boolean inlineReasoning;
    private boolean allowParts;

    ChatContent(ContentFilter output) {
        this.output = output;
    }

    void separateLeadingThink() {
        leading = new StringBuilder();
    }

    void allowParts() {
        allowParts = true;
    }

    // 有些会话把显式的 think 与 text 部件放在同一数组。只将 text 交给原正文状态机，
    // 跨部件的工具前缀仍在同一个实例中判定，未知部件及冲突的推理来源拒绝合并。
    void accept(JsonNode message) {
        // Chat 的密文可以单独成帧，也可以随其它字段分片到达。只拼接，不解释或回调。
        String encrypted = Json.optional(message, "encrypted_content");
        if (encrypted != null) encryptedContent.append(encrypted);

        String thought = Json.optional(message, "reasoning_content");
        String visible;
        if (allowParts && message.path("content").isArray()) {
            var text = new StringBuilder();
            var hidden = new StringBuilder();
            for (var part : message.get("content")) {
                switch (Json.required(part, "type")) {
                    case "text" -> text.append(Json.required(part, "text"));
                    case "think" -> hidden.append(Json.required(part, "think"));
                    case "refusal" -> throw fail(Code.REFUSAL);
                    default -> throw fail(Code.PROTOCOL);
                }
            }
            if (!hidden.isEmpty()) thought = Json.consistent(thought, hidden.toString());
            visible = text.toString();
        } else {
            visible = Json.optional(message, "content");
        }
        if (thought != null) {
            if (inlineReasoning && !thought.isEmpty()) throw fail(Code.CONFLICT);
            hasReasoning = true;
            reasoning.append(thought);
        }
        if (visible != null && !visible.isEmpty()) output.accept(visiblePart(visible));
    }

    // 只在正文绝对开头识别完整标签。跨片寻找结束标签时仅回看可能重叠的字符。
    private String visiblePart(String piece) {
        if (leading == null) return piece;
        int previous = leading.length();
        leading.append(piece);
        if (tag == null) {
            for (ThinkTag candidate : ThinkTag.values()) {
                if (leading.length() < candidate.open.length() && candidate.open.startsWith(leading.toString())) {
                    return "";
                }
                if (leading.indexOf(candidate.open) == 0) {
                    tag = candidate;
                    break;
                }
            }
            if (tag == null) return release(0);
        }
        int start = tag.open.length();
        int close = leading.indexOf(tag.close, Math.max(start, previous - tag.close.length() + 1));
        if (close < 0) return "";
        int nested = leading.indexOf(tag.open, start);
        if (!reasoning.isEmpty() || nested >= 0 && nested < close) throw fail(Code.CONFLICT);
        inlineReasoning = hasReasoning = true;
        reasoning.append(leading, start, close);
        return release(close + tag.close.length());
    }

    private String release(int start) {
        String visible = leading.substring(start);
        leading = null;
        return visible;
    }

    String finish(ObjectNode message) {
        if (leading != null && !leading.isEmpty()) {
            if (tag != null) throw fail(Code.INCOMPLETE);
            output.accept(leading.toString());
        }
        if (hasReasoning) save(message, "reasoning_content", reasoning);
        if (!encryptedContent.isEmpty()) save(message, "encrypted_content", encryptedContent);
        return output.finish();
    }

    private static void save(ObjectNode message, String field, StringBuilder value) {
        String text = value.toString();
        Json.checkUnicode(text);
        message.put(field, text);
    }
}
