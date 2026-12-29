package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

import static dev.toolcall.compat.ToolCallStream.*;
import static dev.toolcall.compat.ToolCallStream.Failure.fail;

/** 一段疑似工具调用的增量解析。push 返回 true 后才能调用 found 取出候选。 */
interface Capture {
    boolean push(char character);
    List<Candidate> found();

    /** 只定位 JSON 结束位置。完整性、重复键和尾随值交给严格 JSON 解码器。 */
    final class Balance {
        private int depth;
        private boolean quoted;
        private boolean escaped;

        boolean push(char c) {
            if (escaped) {
                escaped = false;
            } else if (quoted && c == '\\') {
                escaped = true;
            } else if (c == '"') {
                quoted = !quoted;
            } else if (!quoted) {
                if (c == '[' || c == '{') {
                    depth++;
                    if (depth > Json.MAX_DEPTH) throw fail(Code.LIMIT);
                } else if (c == ']' || c == '}') {
                    depth--;
                    return depth == 0;
                }
            }
            return false;
        }
    }

    /** 裸对象、对象数组、lookup{...} 和 lookup({...})。 */
    final class Bare implements Capture {
        private final String name;
        private final boolean parenthesized;
        private final CallContext context;
        private final StringBuilder data = new StringBuilder();
        private final Balance balance = new Balance();
        private boolean awaitingParenthesis;

        Bare(String name, boolean parenthesized, CallContext context) {
            this.name = name;
            this.parenthesized = parenthesized;
            this.context = context;
        }

        @Override
        public boolean push(char c) {
            if (awaitingParenthesis) {
                if (Character.isWhitespace(c)) return false;
                if (c != ')') throw fail(Code.BAD_ARGUMENTS);
                return true;
            }
            if (data.isEmpty()) {
                if (Character.isWhitespace(c)) return false;
                if (c != '{' && c != '[') throw fail(Code.BAD_ARGUMENTS);
            }
            data.append(c);
            if (!balance.push(c)) return false;
            awaitingParenthesis = parenthesized;
            return !parenthesized;
        }

        @Override
        public List<Candidate> found() {
            if (name == null) return decode(data.toString(), false, context);
            String arguments = Json.arguments(data.toString()).toString();
            return List.of(new Candidate("named-json", name, arguments));
        }
    }

    static List<Candidate> decode(String data, boolean wrapped, CallContext context) {
        JsonNode root = Json.parse(data, Code.BAD_ARGUMENTS);
        if (root.has("tool_calls")) {
            wrapped = true;
            root = root.get("tool_calls");
        }
        String format = wrapped ? "wrapped-json" : "bare-json";
        Iterable<JsonNode> items = root.isArray() ? root : List.of(root);
        List<Candidate> result = new ArrayList<>();
        boolean hasOrdinaryValue = false;
        for (JsonNode item : items) {
            JsonNode function = item.has("function") ? item.get("function") : item;
            if (!function.isObject() || !function.has("name") || !function.has("arguments")) {
                hasOrdinaryValue = true;
                continue;
            }
            String name = Json.required(function, "name");
            if (!context.tools.contains(name)) throw fail(Code.UNLISTED_TOOL);
            JsonNode arguments = function.get("arguments");
            String source = arguments.isTextual() ? arguments.textValue() : arguments.toString();
            String normalized = Json.arguments(source).toString();
            if (result.size() >= context.limits.maxCalls()) throw fail(Code.LIMIT);
            result.add(new Candidate(format, name, normalized));
        }

        // 纯业务 JSON 原样放行。显式工具块不能为空，数组也不能混入普通业务数据。
        if (wrapped && result.isEmpty()) throw fail(Code.PARTIAL_MARKUP);
        if (hasOrdinaryValue && !result.isEmpty()) throw fail(Code.PARTIAL_MARKUP);
        return result;
    }
}
