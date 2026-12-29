package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static dev.toolcall.compat.ToolCallStream.*;
import static dev.toolcall.compat.ToolCallStream.Failure.fail;

/** 单次生成的工具范围、资源上限和提示。两个协议用同一套规则接收原生调用。 */
final class CallContext {
    final Set<String> tools;
    final Limits limits;
    private final Set<Notice> notices = new LinkedHashSet<>();

    CallContext(Set<String> tools, Limits limits) {
        this.tools = Set.copyOf(tools);
        if (this.tools.size() > 1024 || this.tools.stream().anyMatch(s -> !s.matches("[a-zA-Z0-9_.:-]{1,128}"))) {
            throw new IllegalArgumentException("tool names");
        }
        this.limits = Objects.requireNonNull(limits);
    }

    void note(Notice notice) {
        notices.add(notice);
    }

    Set<Notice> notices() {
        return Set.copyOf(notices);
    }

    void addNativeCall(List<Call> calls, JsonNode id, JsonNode name, JsonNode arguments) {
        if (calls.size() >= limits.maxCalls()) throw fail(Code.LIMIT);
        if (id == null || !id.isTextual() || id.textValue().isBlank()) throw fail(Code.BAD_ID);
        String callId = id.textValue();
        if (callId.getBytes(StandardCharsets.UTF_8).length > 256) throw fail(Code.BAD_ID);
        if (calls.stream().anyMatch(call -> call.id().equals(callId))) throw fail(Code.BAD_ID);
        if (name == null || !name.isTextual() || !tools.contains(name.textValue())) throw fail(Code.UNLISTED_TOOL);
        if (arguments == null || !arguments.isTextual()) throw fail(Code.BAD_ARGUMENTS);

        String raw = arguments.textValue();
        if (raw.length() > limits.maxFragmentChars()) throw fail(Code.LIMIT);
        Json.arguments(raw);
        calls.add(new Call(callId, name.textValue(), raw));
    }
}
