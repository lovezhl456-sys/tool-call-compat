package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

import static dev.toolcall.compat.ToolCallStream.*;

interface Capture {
    boolean push(char c);
    List<Candidate> found();

    /** 只找结构结束位置。完整性、重复键、尾随值交给严格 JSON 解码器。 */
    final class Balance {
        private int depth;
        private boolean quoted, escaped;
        boolean push(char c) {
            if (escaped) escaped = false;
            else if (quoted && c == '\\') escaped = true;
            else if (c == '"') quoted = !quoted;
            else if (!quoted) {
                if (c == '[' || c == '{') {
                    if (++depth > 96) throw fail(Code.LIMIT);
                } else if (c == ']' || c == '}') return --depth == 0;
            }
            return false;
        }
    }

    /** 对象、对象数组、已登记的工具名直接跟对象，或工具名加圆括号。 */
    final class Bare implements Capture {
        private final String name;
        private final boolean parens;
        private final ToolCallStream stream;
        private final StringBuilder data = new StringBuilder();
        private final Balance balance = new Balance();
        private boolean awaitClose;

        Bare(String name, boolean parens, ToolCallStream stream) {
            this.name = name;
            this.parens = parens;
            this.stream = stream;
        }

        @Override public boolean push(char c) {
            if (awaitClose) {
                if (Character.isWhitespace(c)) return false;
                if (c != ')') throw fail(Code.BAD_ARGUMENTS);
                return true;
            }
            if (data.isEmpty() && Character.isWhitespace(c)) return false;
            if (data.isEmpty() && c != '{' && c != '[') throw fail(Code.BAD_ARGUMENTS);
            data.append(c);
            if (!balance.push(c)) return false;
            awaitClose = parens;
            return !parens;
        }

        @Override public List<Candidate> found() {
            if (name != null) return List.of(new Candidate("named-json", name, Json.arguments(data.toString()).toString()));
            return decode(data.toString(), false, stream);
        }
    }

    static List<Candidate> decode(String data, boolean explicit, ToolCallStream stream) {
        var node = Json.parse(data, Code.BAD_ARGUMENTS);
        if (node.has("tool_calls")) {
            explicit = true;
            node = node.get("tool_calls");
        }
        List<Candidate> result = new ArrayList<>();
        Iterable<JsonNode> items = node.isArray() ? node : List.of(node);
        boolean unrelated = false;
        for (var item : items) {
            var value = item.has("function") ? item.get("function") : item;
            if (!value.isObject() || !value.has("name") || !value.has("arguments")) {
                unrelated = true;
                continue;
            }
            String name = Json.required(value, "name");
            if (!stream.tools.contains(name)) throw fail(Code.UNLISTED_TOOL);
            var a = value.get("arguments");
            var args = Json.arguments(a.isTextual() ? a.textValue() : a.toString());
            if (result.size() >= stream.limits.maxCalls()) throw fail(Code.LIMIT);
            result.add(new Candidate(explicit ? "wrapped-json" : "bare-json", name, args.toString()));
        }
        if ((explicit && result.isEmpty()) || (unrelated && !result.isEmpty())) throw fail(Code.PARTIAL_MARKUP);
        return result;
    }
}
