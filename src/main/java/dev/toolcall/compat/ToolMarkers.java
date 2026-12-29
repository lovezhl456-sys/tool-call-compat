package dev.toolcall.compat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/** 固定标记只构建一次。具名调用只从本轮白名单生成，匹配表不维护流式游标。 */
final class ToolMarkers {
    private ToolMarkers() {}

    enum Type { XML, NAME, EXAMPLE, ORPHAN }

    private static final String SEPARATORS = " \t\n\r";
    static final Prefix TAGS = buildTags(false);
    static final Prefix GUARDED_TAGS = buildTags(true);

    static final class Prefix {
        private final Map<Character, Prefix> next = new HashMap<>();
        private Type type;
        private int length;

        boolean startsWith(char first) { return next.containsKey(first); }
        Type type() { return type; }
        int length() { return length; }

        private void add(String word, Type type) {
            Prefix node = this;
            for (int i = 0; i < word.length(); i++) {
                node = node.next.computeIfAbsent(word.charAt(i), ignored -> new Prefix());
            }
            node.type = type;
            node.length = word.length();
        }

        // 未命中返回 null。命中不完整的前缀时，返回的节点还没有 type。
        Prefix match(CharSequence text, int start) {
            Prefix node = this;
            for (int i = start; i < text.length() && node.type == null; i++) {
                node = node.next.get(text.charAt(i));
                if (node == null) break;
            }
            return node;
        }
    }

    private static Prefix buildTags(boolean guarded) {
        var tags = new Prefix();
        // 两种模式共用工具标记。严格模式还检查正文中的 HTML 实体形式。
        BiConsumer<String, Type> add = (word, type) -> {
            tags.add(word, type);
            if (!guarded) return;
            tags.add(word.replace("<", "&lt;").replace(">", "&gt;"), type);
            if (word.endsWith(">")) {
                // 确认标签名后的空白即阻断，不等属性或右尖括号。
                for (char separator : SEPARATORS.toCharArray()) {
                    tags.add(word.substring(0, word.length() - 1) + separator, type);
                }
            }
        };
        for (String tag : List.of("tool_call", "tool_calls", "qwen:tool_call", "seed:tool_call", "function_calls")) {
            add.accept("<" + tag + ">", Type.XML);
            add.accept("</" + tag + ">", Type.ORPHAN);
        }
        add.accept("<function=", Type.XML);
        for (char separator : SEPARATORS.toCharArray()) {
            add.accept("<invoke" + separator, Type.XML);
            if (!guarded) tags.add("<example" + separator, Type.EXAMPLE);
        }
        if (!guarded) tags.add("<example>", Type.EXAMPLE);
        for (String prefix : List.of("｜DSML｜", "｜｜DSML｜｜", "|DSML|", "||DSML||")) {
            add.accept("<" + prefix, Type.XML);
            add.accept("</" + prefix, Type.ORPHAN);
        }
        for (String tag : List.of("<previous_tool_call>", "</previous_tool_call>", "</function>",
                "</invoke>", "</parameter>", "<parameter=", "<parameter name=")) {
            add.accept(tag, Type.ORPHAN);
        }
        if (guarded) {
            for (String tag : List.of("<arg_key>", "</arg_key>", "<arg_value>", "</arg_value>")) {
                add.accept(tag, Type.ORPHAN);
            }
            // 这里仅登记可高置信识别的协议边界，不把这些方言变成可执行候选。
            for (String name : List.of("minimax:tool_call", "dots_function_call", "ernie:tool_call",
                    "iquest_tool_call", "zyphra_tool_call", "ifm|tool_calls", "ifm|tool_call",
                    "｜GCML｜tool_calls", "atem:function_calls")) {
                add.accept("<" + name + ">", Type.ORPHAN);
                add.accept("</" + name + ">", Type.ORPHAN);
            }
            // Kimi K2/K3、MiniMax M3 等。open、sep 或 message 自身不是工具标记。
            for (String tag : List.of(
                    "<|tool_calls_section_begin|>", "<|tool_calls_section_end|>", "<|tool_call_begin|>",
                    "<|tool_call_end|>", "<|tool_call_argument_begin|>", "<|tool_call_start|>",
                    "<tool_call_begin>", "<tool_call_end>", "<tool_call_id>", "</tool_call_id>",
                    "<|open|>tools<|sep|>", "<|open|>call tool=", "<|open|>argument key=",
                    "<|close|>call<|sep|>", "<|close|>argument<|sep|>", "<|close|>tools<|sep|>",
                    "]<]minimax[>[", "[TOOL_CALLS]", "<|tools_prefix|>", "<|tools_suffix|>",
                    "<|START_ACTION|>", "<|END_ACTION|>", "<|action_start|> <|plugin|>", "<|action_start|><|plugin|>",
                    "<|tool_call>", "<tool_call|>", "<|python_tag|>", "<|content_invoke_tool_json|>",
                    "<|start|>assistant<|channel|>commentary to=functions.", "<|channel|>commentary to=functions.",
                    "<function name=", "<｜tool_calls_begin｜>", "<｜tool_calls_end｜>", "<｜tool_call_begin｜>",
                    "<｜tool_call_end｜>", "<｜tool_sep｜>")) {
                add.accept(tag, Type.ORPHAN);
            }
            // DeepSeek V3 / V3.1。标记中的「｜」和「▁」须按原字符匹配。
            // 单独出现的分隔符和结束标记也要拦住，兼容模式的解析语法保持不变。
            for (String tag : List.of("<｜tool▁calls▁begin｜>", "<｜tool▁call▁begin｜>", "<｜tool▁sep｜>",
                    "<｜tool▁call▁end｜>", "<｜tool▁calls▁end｜>")) {
                add.accept(tag, Type.ORPHAN);
            }
        }
        return tags;
    }

    static Prefix names(Set<String> tools, boolean guarded) {
        var names = new Prefix();
        for (String tool : tools) {
            names.add(tool + "{", Type.NAME);
            names.add(tool + "(", Type.NAME);
            if (guarded) {
                for (char separator : SEPARATORS.toCharArray()) names.add(tool + separator, Type.NAME);
            }
        }
        return names;
    }

    static final List<String> NEUTRAL_TOKENS = withEntities("<|open|>", "<|close|>", "<|start|>", "<|channel|>");
    static final List<String> RECIPIENT_END = withEntities(
            "<|channel|>analysis <|constrain|>xml<|message|>", "<|message|><atem:function_calls>");
    static final List<String> INVOCATION_END = withEntities("<|content_invoke_tool_json|>");

    private static List<String> withEntities(String... words) {
        var all = new ArrayList<>(List.of(words));
        for (String word : words) all.add(word.replace("<", "&lt;").replace(">", "&gt;"));
        return List.copyOf(all);
    }
}
