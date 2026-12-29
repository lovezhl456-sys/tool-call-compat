package dev.toolcall.compat;

import java.util.HashSet;
import java.util.Set;

import dev.toolcall.compat.ToolCallStream.Code;

import static dev.toolcall.compat.ToolCallStream.Failure.fail;

/** 一个 Chat 调用槽的名称。按增量拼接，重发解释只用于发现歧义，不用来猜选更短的工具。 */
final class ChatToolName {
    private final Set<String> tools;
    private String name;
    private Set<String> replayAlternatives = Set.of();

    ChatToolName(Set<String> tools) {
        this.tools = tools;
    }

    void append(String next) {
        if (next == null || next.isEmpty()) return;
        if (name == null) {
            name = next;
            return;
        }
        if (tools.contains(name)) {
            // 完整名称允许原样重发，禁止换名。如果两次连起来也是登记名称，无法区分两种意图。
            if (!name.equals(next) || tools.contains(name + next)) throw fail(Code.CONFLICT);
            return;
        }

        String combined = name + next;
        if (tools.stream().noneMatch(tool -> tool.startsWith(combined))) throw fail(Code.CONFLICT);
        rememberReplays(next);
        name = combined;
    }

    private void rememberReplays(String next) {
        if (replayAlternatives.isEmpty() && !name.equals(next)) return;
        // 例如 re + re + ad。直到收齐 ad，才能判断 read 和 reread 是否同时合法。
        // 每项都是增量拼接名的不同长度后缀，个数不超过工具名长度。
        var possible = new HashSet<String>();
        if (name.equals(next)) possible.add(name);
        for (String prefix : replayAlternatives) {
            if (prefix.equals(next)) possible.add(prefix);
            if (!tools.contains(prefix)) possible.add(prefix + next);
        }
        replayAlternatives = possible;
    }

    String finish() {
        for (String alternative : replayAlternatives) {
            if (tools.contains(alternative)) throw fail(Code.CONFLICT);
        }
        return name;
    }
}
