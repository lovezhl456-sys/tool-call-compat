package dev.toolcall.compat.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.toolcall.compat.ToolCallStream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.*;

/** 从公开接口验证 Chat 名称分片。策略只应改变正文处理，不应改变原生工具身份。 */
class ToolNameTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> BOTH = Set.of("read", "reread");

    enum Input {
        DATA, SSE, GUARDED_DATA, GUARDED_SSE;

        Result parse(Set<String> tools, String... parts) throws IOException {
            var stream = this == GUARDED_DATA || this == GUARDED_SSE
                    ? ToolCallStream.guarded(Protocol.CHAT, tools, text -> fail("不应输出正文"))
                    : new ToolCallStream(Protocol.CHAT, tools, text -> fail("不应输出正文"));
            var events = new ArrayList<String>();
            for (String part : parts) events.add(frame(part, events.isEmpty()));
            events.add("{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}");
            events.add("[DONE]");
            if (this == SSE || this == GUARDED_SSE) {
                String wire = "data: " + String.join("\n\ndata: ", events) + "\n\n";
                return stream.readSse(new ByteArrayInputStream(wire.getBytes(StandardCharsets.UTF_8)));
            }
            for (var event : events) stream.acceptData(event);
            return stream.finish();
        }
    }

    private static String frame(String name, boolean first) {
        var event = JSON.createObjectNode();
        var call = event.putArray("choices").addObject().putObject("delta")
                .putArray("tool_calls").addObject().put("index", 0);
        if (first) call.put("id", "A").put("type", "function");
        call.putObject("function").put("name", name).put("arguments", first ? "{}" : "");
        return event.toString();
    }

    private static void assertNative(String expected, Result result) {
        assertEquals(Kind.NATIVE, result.kind());
        assertEquals(List.of(new Call("A", expected, "{}")), result.calls());
        assertTrue(result.notices().isEmpty());
    }

    @ParameterizedTest
    @EnumSource(Input.class)
    void ambiguousRepeatedPrefixCannotSelectAnotherTool(Input input) {
        assertEquals(Code.CONFLICT, assertThrows(Failure.class,
                () -> input.parse(BOTH, "re", "re", "ad")).code());
    }

    @ParameterizedTest
    @EnumSource(Input.class)
    void preservesRepeatedCharactersWhenOnlyOneNameFits(Input input) throws IOException {
        assertNative("reread", input.parse(Set.of("reread"), "re", "re", "ad"));
        assertNative("reread", input.parse(Set.of("reread", "reload"), "re", "re", "ad"));
        assertNative("reread", input.parse(Set.of("reread", "reader"), "re", "re", "ad"));
    }

    @ParameterizedTest
    @EnumSource(Input.class)
    void allPartitionsOfAnUnambiguousNameAgree(Input input) throws IOException {
        String name = "reread";
        // 5 处字符间隙各自可切或不切，包含 re + re + ad 以及 r + e + re + a + d。
        for (int mask = 0; mask < 1 << (name.length() - 1); mask++) {
            var parts = new ArrayList<String>();
            int start = 0;
            for (int i = 1; i < name.length(); i++) {
                if ((mask & (1 << (i - 1))) == 0) continue;
                parts.add(name.substring(start, i));
                start = i;
            }
            parts.add(name.substring(start));
            assertNative(name, input.parse(Set.of(name), parts.toArray(String[]::new)));
        }
    }

    @ParameterizedTest
    @EnumSource(Input.class)
    void neverShortensAnUnlistedNameToFitTheToolSet(Input input) {
        assertEquals(Code.CONFLICT, assertThrows(Failure.class,
                () -> input.parse(Set.of("read"), "re", "re", "ad")).code());
        assertEquals(Code.UNLISTED_TOOL, assertThrows(Failure.class,
                () -> input.parse(Set.of("read"), "reread")).code());
    }

    @ParameterizedTest
    @EnumSource(Input.class)
    void ordinarySplitsEmptyDeltasAndFullReplaysStillWork(Input input) throws IOException {
        assertNative("reread", input.parse(BOTH, "reread"));
        assertNative("reread", input.parse(BOTH, "re", "", null, "read"));
        assertNative("reread", input.parse(BOTH, "reread", "reread"));
        assertNative("read", input.parse(BOTH, "read", "read"));
    }

    @ParameterizedTest
    @EnumSource(Input.class)
    void neverExtendsAnAlreadyCompleteName(Input input) {
        assertEquals(Code.CONFLICT, assertThrows(Failure.class,
                () -> input.parse(Set.of("read", "reader"), "read", "er")).code());
        assertEquals(Code.CONFLICT, assertThrows(Failure.class,
                () -> input.parse(Set.of("go", "gogo"), "go", "go")).code());
    }
}
