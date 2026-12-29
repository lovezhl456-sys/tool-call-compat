package dev.toolcall.compat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static dev.toolcall.compat.StreamFixtures.*;
import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.*;

class ProtocolTest {
    private static final String STOP = "{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}";
    private static final String TOOLS = STOP.replace("stop", "tool_calls");

    private static ObjectNode part(int index, String id, String name, String arguments) {
        var part = Json.obj().put("index", index).put("id", id).put("type", "function");
        part.putObject("function").put("name", name).put("arguments", arguments);
        return part;
    }

    private static String frame(ObjectNode... parts) {
        var root = Json.obj();
        var choice = root.putArray("choices").addObject().put("index", 0);
        var calls = choice.putObject("delta").putArray("tool_calls");
        for (var part : parts) calls.add(part);
        return root.toString();
    }

    private static ToolCallStream session(String... frames) {
        var stream = chat(new ArrayList<>());
        for (String data : frames) stream.acceptData(data);
        return stream;
    }

    private static Result nativeResult(String... frames) {
        var stream = session(frames);
        stream.acceptData(TOOLS);
        stream.acceptData("[DONE]");
        return stream.finish();
    }

    @Test
    void repeatedSlotInOneDeltaIsDistinctFromOrdinaryContinuation() {
        var open = part(0, "A", "lookup", "{");
        var close = part(0, "A", null, "}");
        var joined = nativeResult(frame(open, close));
        var separate = nativeResult(frame(open), frame(close));
        assertEquals(separate.calls(), joined.calls());
        assertEquals(Set.of(Notice.DUPLICATE_DELTA_INDEX), joined.notices());
        assertTrue(separate.notices().isEmpty());
        assertEquals(Code.CONFLICT, assertThrows(Failure.class, () ->
                nativeResult(frame(open, part(0, "B", null, "}")))).code());
    }

    @Test
    void interleavedStreamingAndUsage() {
        var stream = session(
                frame(part(0, "A", "lookup", "{\"x\":"), part(1, "B", "echo", "{")),
                frame(part(1, "", null, "}")),
                frame(part(0, null, null, "1}")),
                TOOLS, "{\"choices\":[],\"usage\":{\"total_tokens\":9}}", "[DONE]");
        Result result = stream.finish();
        assertEquals(List.of("A", "B"), result.calls().stream().map(Call::id).toList());
        assertEquals("{\"x\":1}", result.calls().getFirst().arguments());
        assertEquals(Set.of(Notice.EMPTY_DELTA_ID), result.notices());
        assertTrue(result.responseJson().contains("\"total_tokens\":9"));
        assertThrows(IllegalStateException.class, stream::finish);
    }

    @Test
    void streamingNameAndImplicitIndex() {
        var first = part(0, "A", "look", "{");
        var last = part(0, null, "up", "}");
        first.remove("index");
        last.remove("index");
        var result = nativeResult(frame(first), frame(last));
        assertEquals("lookup", result.calls().getFirst().name());
        assertTrue(result.notices().contains(Notice.IMPLICIT_INDEX));
    }

    @Test
    void choiceIsolationAndIdentityConflicts() {
        String start = frame(part(0, "a", "lookup", "{"));
        for (String conflict : List.of(
                frame(part(0, "b", "lookup", "}")), frame(part(0, "a", "echo", "}")),
                "{\"choices\":[{\"index\":1,\"delta\":{}}]}", "{\"choices\":[{},{}]}")) {
            assertThrows(Failure.class, () -> session(start, conflict));
        }
        for (String invalid : List.of(
                frame(part(1, "a", "echo", "{}")), frame(part(0, "", "echo", "{}")),
                frame(part(0, "a", null, "{}")), frame(part(0, "a", "unregistered", "{}")))) {
            assertThrows(Failure.class, () -> nativeResult(invalid));
        }
    }

    @Test
    void duplicateNativeIdHasItsOwnFailureCode() {
        var duplicate = frame(part(0, "a", "echo", "{}"), part(1, "a", "echo", "{}"));
        assertEquals(Code.BAD_ID, assertThrows(Failure.class, () -> nativeResult(duplicate)).code());
    }

    @Test
    void stopWithValidNativeCallsIsNotLost() {
        var result = end(session(frame(part(0, "a", "echo", "{}"))));
        assertEquals(Kind.NATIVE, result.kind());
        assertEquals(Set.of(Notice.STOP_WITH_CALLS), result.notices());
        assertTrue(result.responseJson().contains("\"finish_reason\":\"tool_calls\""));
    }

    @Test
    void exactMirrorOnlyDispatchedViaNative() {
        String nativeFrame = frame(part(0, "a", "lookup", "{ \"x\" : \"甲\" }"));
        var result = nativeResult(delta("开始" + CALL + "结束"), nativeFrame);
        assertEquals(Kind.NATIVE, result.kind());
        assertEquals(1, result.calls().size());
        assertEquals(1, result.candidates().size());
        assertEquals("开始结束", result.text());
        assertTrue(result.notices().contains(Notice.MIRRORED_TEXT));
        assertFalse(result.responseJson().contains("<tool_call>"));
        assertThrows(Failure.class, () -> nativeResult(delta(CALL + CALL), nativeFrame));
        assertThrows(Failure.class, () -> nativeResult(nativeFrame, delta(CALL.replace("甲", "乙"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "not-json", "{} {}", "[]", "null", "{\"x\":1,\"x\":2}", "{\"x\":\"\\ud800\"}"})
    void strictArguments(String arguments) {
        assertThrows(Failure.class, () -> nativeResult(frame(part(0, "a", "echo", arguments))));
    }

    @Test
    void explicitTerminalAndRefusal() {
        assertThrows(Failure.class, () -> session(STOP).finish());
        assertThrows(Failure.class, () -> session("[DONE]"));
        assertThrows(Failure.class, () -> session(TOOLS, "[DONE]").finish());
        assertThrows(Failure.class, () -> session(STOP, "[DONE]", delta("late")));
        var truncated = STOP.replace("stop", "length");
        assertEquals(Code.FINISH_REASON, assertThrows(Failure.class, () -> session(truncated)).code());
        assertThrows(Failure.class, () -> session("{\"error\":{\"message\":\"x\"}}"));
        assertThrows(Failure.class, () -> session("{\"choices\":[{\"delta\":{\"refusal\":\"no\"}}]}"));
        assertThrows(Failure.class, () -> session("{\"choices\":[],\"choices\":[]}"));
    }

    @Test
    void byteAtATimeAndMultilineEvent() throws IOException {
        String data = "\uFEFF: ping\r\n\r\nid: a\r\ndata: {\"choices\":\r\n"
                + "data: [{\"delta\":{\"content\":\"你好🙂\"}}]}\r\n\r\n"
                + "data:" + STOP + "\r\rdata: [DONE]\n\n";
        var input = new ByteArrayInputStream(data.getBytes(StandardCharsets.UTF_8)) {
            @Override
            public synchronized int read(byte[] buffer, int offset, int length) {
                return super.read(buffer, offset, Math.min(1, length));
            }
        };
        assertEquals("你好🙂", session().readSse(input).text());
    }

    @Test
    void doesNotReadAfterTerminal() throws IOException {
        String data = ": keepalive\n\ndata:\n\ndata: " + delta("首字") + "\n\ndata: " + STOP + "\n\ndata: [DONE]\n\n";
        var input = new ByteArrayInputStream(data.getBytes(StandardCharsets.UTF_8)) {
            @Override
            public synchronized int read(byte[] buffer, int offset, int length) {
                if (available() == 0) throw new AssertionError("终态后仍在等待断开");
                return super.read(buffer, offset, length);
            }
        };
        assertEquals("首字", session().readSse(input).text());
    }

    @Test
    void independentConfirmationRequiresSameOrderAndCompleteArguments() {
        var lookup = new Candidate("xml", "lookup", "{\"a\":1,\"b\":2}");
        var echo = new Candidate("xml", "echo", "{}");
        var first = new Call("c1", "lookup", "{\"b\":2,\"a\":1}");
        var second = new Call("c2", "echo", "{}");
        var candidates = List.of(lookup, echo);
        assertTrue(ToolCallStream.matches(candidates, List.of(first, second)));
        assertFalse(ToolCallStream.matches(candidates, List.of(second, first)));
        assertFalse(ToolCallStream.matches(candidates, List.of(first)));
        assertFalse(ToolCallStream.matches(List.of(lookup), List.of(new Call("c", "lookup", "{\"a\":1}"))));
        assertFalse(ToolCallStream.matches(List.of(), List.of()));
    }

    @Test
    void malformedOrTruncatedWire() {
        var invalidUtf8 = new ByteArrayInputStream(new byte[]{-64, 10});
        assertThrows(Failure.class, () -> session().readSse(invalidUtf8));
        var truncated = ("data: " + STOP + "\n\ndata: [DONE]\n").getBytes(StandardCharsets.UTF_8);
        assertThrows(Failure.class, () -> session().readSse(new ByteArrayInputStream(truncated)));
    }

    @Test
    void boundedInputAndNoCredentialEcho() {
        String marker = "synthetic-private-field";
        var limited = new ToolCallStream(Protocol.CHAT, Set.of("echo"), ignored -> {}, new Limits(512, 10, 2));
        var error = assertThrows(Failure.class, () -> limited.acceptData(delta("<tool_call>" + marker)));
        assertEquals(Code.LIMIT, error.code());
        assertFalse(error.toString().contains(marker));
        var result = nativeResult(frame(part(0, "a", "echo", "{\"text\":\"" + marker + "\"}")));
        assertFalse((result.toString() + result.calls()).contains(marker));
        assertThrows(Failure.class, () -> session().acceptData(" ".repeat(1_048_577)));
    }

    @Test
    void commonInputConstraints() {
        var schema = Json.object("""
                {
                  "type": "object",
                  "required": ["qty"],
                  "additionalProperties": false,
                  "properties": {
                    "qty": {"type": "integer", "minimum": 1, "maximum": 10},
                    "tags": {"type": "array", "items": {"type": ["string", "null"], "enum": ["x", null]}}
                  }
                }
                """, Code.PROTOCOL);
        assertDoesNotThrow(() -> ArgumentChecks.validate("{\"qty\":2,\"tags\":[null,\"x\"]}", schema));
        for (String invalid : List.of("{}", "{\"qty\":\"2\"}", "{\"qty\":1.01}", "{\"qty\":11}",
                "{\"qty\":2,\"tags\":[\"y\"]}", "{\"qty\":1,\"extra\":true}")) {
            assertThrows(Failure.class, () -> ArgumentChecks.validate(invalid, schema));
        }
    }

    @Test
    void requestsDoNotShareState() throws Exception {
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = IntStream.range(0, 128).mapToObj(index ->
                    threads.submit(() -> pieces("a" + index + "<to", CALL.substring(3), "z").text())).toList();
            for (int index = 0; index < futures.size(); index++) {
                assertEquals("a" + index + "z", futures.get(index).get());
            }
        }
    }
}
