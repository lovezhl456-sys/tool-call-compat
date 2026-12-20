package dev.toolcall.compat;

import org.junit.jupiter.api.Test;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.*;

class PrivacyTest {
    // 特意选用可读的合成标记，避免测试本身包含真实业务数据。
    private static final String MARKER = "synthetic-private-value";

    @Test
    void summariesNeverPrintCallerProvidedFields() {
        var call = new Call(MARKER, MARKER, MARKER);
        var candidate = new Candidate(MARKER, MARKER, MARKER);
        var result = new Result(Kind.REVIEW, MARKER, List.of(), List.of(candidate), Set.of(), MARKER);

        assertFalse(call.toString().contains(MARKER));
        assertFalse(candidate.toString().contains(MARKER));
        assertFalse(result.toString().contains(MARKER));
    }

    @Test
    void parserFailureOmitsInputAndNestedException() {
        var stream = StreamFixtures.chat(new ArrayList<>());
        var error = assertThrows(Failure.class, () -> stream.acceptData("{\"" + MARKER + "\":broken}"));
        assertPrivateFailure(Code.PROTOCOL, error);
        assertThrows(IllegalStateException.class, stream::finish);
    }

    @Test
    void upstreamErrorIsNotCopiedIntoStackTrace() {
        var stream = StreamFixtures.chat(new ArrayList<>());
        String body = "{\"error\":{\"message\":\"" + MARKER + "\"}}";
        assertPrivateFailure(Code.UPSTREAM, assertThrows(Failure.class, () -> stream.readJson(body)));
    }

    @Test
    void invalidArgumentsDoNotExposeTheRejectedValue() {
        var schema = Json.object("""
                {"type":"object","properties":{"id":{"type":"integer"}}}
                """, Code.PROTOCOL);
        String arguments = "{\"id\":\"" + MARKER + "\"}";
        var error = assertThrows(Failure.class, () -> ArgumentChecks.validate(arguments, schema));
        assertPrivateFailure(Code.BAD_ARGUMENTS, error);
    }

    @Test
    void chatKeepsReasoningForContinuationOnly() {
        var visible = new ArrayList<String>();
        var stream = StreamFixtures.chat(visible);
        var event = Json.obj();
        event.putArray("choices").addObject().putObject("delta")
                .put("reasoning_content", MARKER)
                .put("content", "已完成");
        stream.acceptData(event.toString());
        var result = StreamFixtures.end(stream);

        assertEquals(List.of("已完成"), visible);
        assertEquals("已完成", result.text());
        assertFalse(result.toString().contains(MARKER));
        assertTrue(result.responseJson().contains(MARKER));
    }

    @Test
    void markupArgumentsStayInTheReviewCandidate() {
        var visible = new ArrayList<String>();
        var stream = StreamFixtures.chat(visible);
        stream.acceptData(StreamFixtures.delta("前<tool_"));
        stream.acceptData(StreamFixtures.delta("call><function=lookup><parameter=id>" + MARKER));
        stream.acceptData(StreamFixtures.delta("</parameter></function></tool_call>后"));
        var result = StreamFixtures.end(stream);

        assertEquals(List.of("前", "后"), visible);
        assertEquals(Kind.REVIEW, result.kind());
        assertFalse(result.responseJson().contains(MARKER));
        assertFalse(result.candidates().toString().contains(MARKER));
        assertTrue(result.candidates().getFirst().arguments().contains(MARKER));
        assertTrue(result.calls().isEmpty());
    }

    private static void assertPrivateFailure(Code expected, Failure failure) {
        assertEquals(expected, failure.code());
        assertNull(failure.getCause());
        var trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace));
        assertFalse(trace.toString().contains(MARKER));
    }
}
