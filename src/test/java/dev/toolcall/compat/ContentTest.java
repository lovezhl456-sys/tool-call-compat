package dev.toolcall.compat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.*;

class ContentTest {
    static final String CALL = "<tool_call>{\"name\":\"lookup\",\"arguments\":{\"x\":\"甲\"}}</tool_call>";
    private static final String XML = "<function=lookup><parameter=x>甲</parameter></function>";
    private static final String INVOKE = "<invoke name='lookup'><parameter name='x'>甲</parameter></invoke>";
    private static final String DSML = "<｜DSML｜ calls>\n<｜DSML｜ invoke name=\"lookup\">"
            + "<｜DSML｜ parameter name=\"x\" string=\"true\">甲</｜DSML｜ parameter>"
            + "</｜DSML｜ invoke>\n</｜DSML｜ calls>";

    static ToolCallStream chat(List<String> chunks) {
        return new ToolCallStream(Protocol.CHAT, Set.of("lookup", "echo"), chunks::add);
    }

    static String delta(String text) {
        var frame = Json.obj();
        frame.putArray("choices").addObject().putObject("delta").put("content", text);
        return frame.toString();
    }

    static Result end(ToolCallStream stream) {
        stream.acceptData("{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}");
        stream.acceptData("[DONE]");
        return stream.finish();
    }

    static Result pieces(String... parts) {
        var chunks = new ArrayList<String>();
        var stream = chat(chunks);
        for (String part : parts) stream.acceptData(delta(part));
        var result = end(stream);
        assertEquals(result.text(), String.join("", chunks));
        return result;
    }

    private static String[] codeUnits(String text) {
        // 故意拆开代理对，确保回调能重新拼好非 BMP 字符。
        return text.chars().mapToObj(c -> String.valueOf((char) c)).toArray(String[]::new);
    }

    private static String firstArgument(Result result) {
        String arguments = result.candidates().getFirst().arguments();
        return Json.arguments(arguments).path("x").asText();
    }

    @Test
    void firstOrdinaryCharacterIsReleasedWithoutAnotherEvent() {
        var out = new ArrayList<String>();
        var stream = chat(out);
        stream.acceptData(delta("您"));
        assertEquals(List.of("您"), out);
        stream.acceptData(delta("好。<to"));
        assertEquals(List.of("您", "好。"), out);
        stream.acceptData(delta("day>"));
        assertEquals("您好。<today>", String.join("", out));
        assertEquals(Kind.TEXT, end(stream).kind());
    }

    @Test
    void allTwoPieceSplitsAndOneCharacterFrames() {
        var formats = List.of(
                CALL, XML, "<tool_call>" + XML + "</tool_call>",
                INVOKE, "<function_calls>" + INVOKE + "</function_calls>",
                DSML, DSML.replace("｜", "｜｜"), DSML.replace("｜ ", "｜"),
                "lookup{\"x\":\"甲\"}", "lookup({\"x\":\"甲\"})",
                "{\"name\":\"lookup\",\"arguments\":{\"x\":\"甲\"}}",
                "[{\"function\":{\"name\":\"lookup\",\"arguments\":\"{\\\"x\\\":\\\"甲\\\"}\"}}]");
        int tested = 0;
        for (String body : formats) {
            String raw = "中文。🙂\n" + body + "继续。";
            var baseline = pieces(raw);
            assertEquals("中文。🙂\n继续。", baseline.text());
            assertEquals(Kind.REVIEW, baseline.kind());
            assertEquals("甲", firstArgument(baseline));
            assertTrue(baseline.calls().isEmpty());
            for (int i = 0; i <= raw.length(); i++) {
                var split = pieces(raw.substring(0, i), raw.substring(i));
                assertEquals(baseline, split, "split " + i);
                tested++;
            }
            assertEquals(baseline, pieces(codeUnits(raw)));
        }
        System.out.println("two-piece splits=" + tested);
    }

    @Test
    void literalClosingMarkerInNestedJsonIsData() {
        var result = pieces(CALL.replace("甲", "转义\\\"</tool_call>[{}]\\\\尾部"), "余下");
        assertEquals("余下", result.text());
        assertEquals("转义\"</tool_call>[{}]\\尾部", firstArgument(result));
    }

    @Test
    void escapedParameterValuesAreDecodedOnceWithoutTrimming() {
        String value = "\n  001 &amp;lt; &lt; &quot; </function> \r\n";
        var result = pieces(XML.replace("甲", value));
        assertEquals("  001 &lt; < \" </function> ", firstArgument(result));
    }

    @Test
    void dsmlBooleanAndStringAreDifferent() {
        String text = DSML.replace("甲", "false");
        String bool = text.replace("string=\"true\"", "string=\"false\"");
        var candidates = pieces(bool, text).candidates();
        assertTrue(Json.arguments(candidates.getFirst().arguments()).path("x").isBoolean());
        assertTrue(Json.arguments(candidates.getLast().arguments()).path("x").isTextual());
    }

    @Test
    void onlyMatchingSpanIsRemoved() {
        var result = pieces("a<", CALL + "b", INVOKE, "c", DSML);
        assertEquals("a<bc", result.text());
        assertEquals(3, result.candidates().size());
    }

    @Test
    void codeAndExampleGuardsSurviveEverySplit() {
        var examples = List.of(
                "`" + CALL + "`", "```xml\n" + XML + "\n```\n",
                "~~~~xml\n" + CALL + "\n~~~\n" + DSML + "\n~~~~\n",
                "<example lang='tool'>" + INVOKE + "</example>", "`<example>`");
        for (String literal : examples) {
            var result = pieces(codeUnits(literal + " " + CALL));
            assertEquals(literal + " ", result.text());
            assertEquals(1, result.candidates().size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "您好，2 < 3。", "<today>", "金额 <", "[普通说明]", "没有工具", "lookup is a word",
            "lookup()", "lookup(s) 返回查询结果", "lookup( 123 )", "{\"answer\":\"查到了\"}",
            "{\"name\":\"甲\",\"age\":25}", "[{\"sku\":\"a\"}]", "`<tool_call>`"
    })
    void preserveOrdinaryText(String raw) {
        assertEquals(raw, pieces(raw).text());
        assertEquals(raw, pieces(codeUnits(raw)).text());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<tool_c", "<tool_call>{", "<function=lookup><parameter=x>内容</function>",
            "<invoke name='lookup'>", "<｜DSML｜ parameter name=\"x\">甲", "</｜DSML｜ calls>",
            "<previous_tool_call>", "<tool_call>{\"name\":\"lookup\",\"arguments\":{}}</tool_ca", "</parameter>"
    })
    void truncatedOrOrphanMarkerNeverLeaks(String raw) {
        var out = new ArrayList<String>();
        var stream = chat(out);
        assertThrows(Failure.class, () -> {
            for (String piece : codeUnits(raw)) stream.acceptData(delta(piece));
            end(stream);
        });
        assertTrue(out.isEmpty());
        assertThrows(IllegalStateException.class, stream::finish);
    }

    @Test
    void ambiguousParameterKeepsItsOriginalCandidateAndWarnsTheCaller() {
        String nested = "甲 a<b><｜DSML｜parameter name=\"day\" string=\"true\">乙";
        var result = pieces(codeUnits(DSML.replace("甲", nested)));
        assertEquals(Kind.REVIEW, result.kind());
        assertEquals(nested, firstArgument(result));
        assertTrue(result.notices().contains(Notice.AMBIGUOUS_PARAMETER));
        assertTrue(result.calls().isEmpty());
        assertFalse(pieces(DSML.replace("甲", "a < b && c > d")).notices().contains(Notice.AMBIGUOUS_PARAMETER));
        assertTrue(pieces(XML.replace("甲", "甲<parameter=y>乙")).notices().contains(Notice.AMBIGUOUS_PARAMETER));
    }

    @Test
    void unmappedAndInvalidArguments() {
        String unknown = CALL.replace("lookup", "not_registered");
        String duplicate = XML.replace("</function>", "<parameter=x>乙</parameter></function>");
        assertEquals(Code.UNLISTED_TOOL, assertThrows(Failure.class, () -> pieces(unknown)).code());
        assertEquals(Code.BAD_ARGUMENTS, assertThrows(Failure.class, () -> pieces(duplicate)).code());
    }

    @Test
    void toolDisabledDoesNotMangleLiterature() {
        var stream = new ToolCallStream(Protocol.CHAT, Set.of(), ignored -> {});
        stream.acceptData(delta(CALL));
        assertEquals(CALL, end(stream).text());
    }
}
