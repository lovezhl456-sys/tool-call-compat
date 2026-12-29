package dev.toolcall.compat;

import java.util.function.Consumer;

import static dev.toolcall.compat.ToolCallStream.*;
import static dev.toolcall.compat.ToolCallStream.Failure.fail;

/** 只在明确选择的纯讲解请求中使用。不会从示例恢复候选或原生调用。 */
final class FencedExamples {
    private static final String OPEN = "<tool_call>";
    private static final String CLOSE = "</tool_call>";

    private FencedExamples() {}

    /** 只有行首的完整围栏可以容纳工具示例。行内片段仍然检查所有调用信号。 */
    static int end(StringBuilder text, int start, boolean lineStart, int limit, Consumer<String> guard) {
        char mark = text.charAt(start);
        int info = markers(text, start, mark);
        int width = info - start;
        if (width == 1 && mark == '`') return inline(text, start, limit, guard);
        if (!lineStart || width < 3 || info == text.length()) return info;
        int end = lineEnd(text, info);
        if (end - info > 64) throw fail(Code.LIMIT);
        String language = text.substring(info, end).strip();
        if (!language.matches("[a-zA-Z0-9_+#.-]{0,32}")) throw incomplete();
        int body = nextLine(text, end);
        int line = body;
        while (line < text.length()) {
            end = lineEnd(text, line);
            if (end - start > limit) throw fail(Code.LIMIT);
            int left = line;
            while (left < end && text.charAt(left) == ' ' && left - line < 3) left++;
            int right = markers(text, left, mark);
            if (right - left >= width) {
                if (!text.substring(right, end).isBlank()) throw incomplete();
                checkBody(text.substring(body, line).strip(), text, start, guard);
                return end;
            }
            line = nextLine(text, end);
        }
        throw incomplete();
    }

    private static int inline(StringBuilder text, int start, int limit, Consumer<String> guard) {
        int right = start + 1;
        while (right < text.length() && text.charAt(right) != '`') {
            char c = text.charAt(right);
            if (c == '\n' || c == '\r') return start;
            if (right - start > limit) throw fail(Code.LIMIT);
            right++;
        }
        if (right == text.length()) return start;
        checkCode(text.substring(start + 1, right), guard);
        return right + 1;
    }

    private static int markers(StringBuilder text, int start, char mark) {
        int pos = start;
        while (pos < text.length() && text.charAt(pos) == mark) {
            if (pos - start >= 32) throw fail(Code.LIMIT);
            pos++;
        }
        return pos;
    }

    private static int lineEnd(StringBuilder text, int pos) {
        while (pos < text.length() && text.charAt(pos) != '\r' && text.charAt(pos) != '\n') pos++;
        return pos;
    }

    private static int nextLine(StringBuilder text, int end) {
        if (end == text.length()) return end;
        if (text.charAt(end) == '\r' && end + 1 < text.length() && text.charAt(end + 1) == '\n') return end + 2;
        return end + 1;
    }

    private static BlockedText incomplete() {
        return new BlockedText(BlockReason.PARTIAL_MARKUP);
    }

    private static void checkBody(String body, StringBuilder text, int start, Consumer<String> guard) {
        boolean wrapped = body.startsWith(OPEN);
        if (wrapped) {
            if (!body.endsWith(CLOSE)) throw incomplete();
            body = body.substring(OPEN.length(), body.length() - CLOSE.length()).strip();
        }
        // 以 [ 开头的清单和图示并非 JSON 对象数组。和普通正文一样只识别对象形状。
        if (wrapped || body.startsWith("{") || body.startsWith("[") && body.substring(1).stripLeading().startsWith("{")) {
            var value = Json.parse(body, Code.BAD_ARGUMENTS);
            if (wrapped || value.has("name") && value.has("arguments")) {
                // 单独一段用围栏包住的真实调用仍然拦截。示例只接受带引导语的一份完整调用对象。
                if (!introduced(text, start) || value.size() != 2 || !value.path("name").isTextual()
                        || !value.path("name").textValue().matches("[a-zA-Z0-9_.:-]{1,128}")
                        || !value.path("arguments").isObject()) {
                    throw new BlockedText(BlockReason.TOOL_JSON);
                }
                value = value.get("arguments");
            }
            GuardedJson.check(value, decoded -> {
                Json.checkUnicode(decoded);
                // 完整 JSON 中的单个小于号是常用比较符，不能当成截断的标签。
                if (!decoded.equals("<")) guard.accept(decoded);
            });
            return;
        }
        checkCode(body, guard);
    }

    private static void checkCode(String body, Consumer<String> guard) {
        // Python 字典、公式等不是 JSON。仍检查工具标记和名称，拒绝可能隐藏结构的转义或调用键。
        guard.accept(body);
        boolean possibleObject = body.indexOf('{') >= 0;
        if (body.contains("\\u") || possibleObject && (body.contains("tool_call") || body.contains("function_call")
                || body.contains("arguments") && body.contains("name"))) throw new BlockedText(BlockReason.TOOL_JSON);
    }

    private static boolean introduced(StringBuilder text, int start) {
        int end = start;
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) end--;
        if (end == 0 || (text.charAt(end - 1) != ':' && text.charAt(end - 1) != '：')) return false;
        for (int i = end - 2; i >= 0 && end - i <= 256; i--) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r') break;
            if (Character.isLetter(c)) return true;
        }
        return false;
    }
}
