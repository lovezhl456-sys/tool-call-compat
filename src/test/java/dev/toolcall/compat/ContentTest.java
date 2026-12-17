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
    static final String XML = "<function=lookup><parameter=x>甲</parameter></function>";
    static final String INVOKE = "<invoke name='lookup'><parameter name='x'>甲</parameter></invoke>";
    static final String DSML = "<｜DSML｜ calls>\n<｜DSML｜ invoke name=\"lookup\">" +
            "<｜DSML｜ parameter name=\"x\" string=\"true\">甲</｜DSML｜ parameter>" +
            "</｜DSML｜ invoke>\n</｜DSML｜ calls>";
    static ToolCallStream chat(List<String> chunks) {
        return new ToolCallStream(Protocol.CHAT, Set.of("lookup", "echo"), chunks::add);
    }
    static String delta(String s) {
        var frame = Json.obj();
        frame.putArray("choices").addObject().putObject("delta").put("content", s);
        return frame.toString();
    }
    static Result end(ToolCallStream s) {
        s.acceptData("{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}");
        s.acceptData("[DONE]");
        return s.finish();
    }
    static Result pieces(String... parts) {
        var chunks = new ArrayList<String>();
        var stream = chat(chunks);
        for (String part : parts) stream.acceptData(delta(part));
        var result = end(stream);
        assertEquals(result.text(), String.join("", chunks));
        return result;
    }
    @Test void firstOrdinaryCharacterIsReleasedWithoutAnotherEvent() {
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
    @Test void allTwoPieceSplitsAndOneCharacterFrames() {
        int tested = 0;
        for (String body : List.of(CALL, XML, "<tool_call>" + XML + "</tool_call>", INVOKE,
                "<function_calls>" + INVOKE + "</function_calls>", DSML, DSML.replace("｜","｜｜"),
                DSML.replace("｜ ", "｜"), "lookup{\"x\":\"甲\"}", "lookup({\"x\":\"甲\"})",
                "{\"name\":\"lookup\",\"arguments\":{\"x\":\"甲\"}}",
                "[{\"function\":{\"name\":\"lookup\",\"arguments\":\"{\\\"x\\\":\\\"甲\\\"}\"}}]")) {
            String raw = "中文。🙂\n" + body + "继续。";
            var baseline = pieces(raw);
            assertEquals("中文。🙂\n继续。",baseline.text());
            assertEquals(Kind.REVIEW,baseline.kind());
            assertEquals("甲",Json.arguments(baseline.candidates().getFirst().arguments()).path("x").asText());
            assertTrue(baseline.calls().isEmpty());
            for (int i=0;i<=raw.length();i++) {
                assertEquals(baseline, pieces(raw.substring(0,i),raw.substring(i)), "split " + i);
                tested++;
            }
            assertEquals(baseline, pieces(raw.chars().mapToObj(c -> String.valueOf((char)c)).toArray(String[]::new)));
        }
        System.out.println("two-piece splits=" + tested);
    }
    @Test void literalClosingMarkerInNestedJsonIsData() {
        var r = pieces(CALL.replace("甲", "转义\\\"</tool_call>[{}]\\\\尾部"), "余下");
        assertEquals("余下",r.text());
        assertEquals("转义\"</tool_call>[{}]\\尾部",Json.arguments(r.candidates().getFirst().arguments()).path("x").asText());
    }
    @Test void escapedParameterValuesAreDecodedOnceWithoutTrimming() {
        String value = "\n  001 &amp;lt; &lt; &quot; </function> \r\n";
        var r = pieces(XML.replace("甲",value));
        assertEquals("  001 &lt; < \" </function> ",Json.arguments(r.candidates().getFirst().arguments()).path("x").asText());
    }
    @Test void dsmlBooleanAndStringAreDifferent() {
        var r=pieces(DSML.replace("甲","false").replace("string=\"true\"","string=\"false\""), DSML.replace("甲","false"));
        assertTrue(Json.arguments(r.candidates().getFirst().arguments()).path("x").isBoolean());
        assertTrue(Json.arguments(r.candidates().getLast().arguments()).path("x").isTextual());
    }
    @Test void onlyMatchingSpanIsRemoved() {
        var result = pieces("a<",CALL+"b",INVOKE,"c",DSML);
        assertEquals("a<bc",result.text());
        assertEquals(3,result.candidates().size());
    }
    @Test void codeAndExampleGuardsSurviveEverySplit() {
        for (String literal : List.of("`"+CALL+"`","```xml\n"+XML+"\n```\n","~~~~xml\n"+CALL+"\n~~~\n"+DSML+"\n~~~~\n",
                "<example lang='tool'>"+INVOKE+"</example>", "`<example>`")) {
            String raw=literal+" "+CALL;
            var r=pieces(raw.chars().mapToObj(c -> String.valueOf((char)c)).toArray(String[]::new));
            assertEquals(literal+" ",r.text());
            assertEquals(1,r.candidates().size());
        }
    }
    @ParameterizedTest @ValueSource(strings={"您好，2 < 3。","<today>","金额 <","[普通说明]","没有工具","lookup is a word","lookup()","lookup(s) 返回查询结果","lookup( 123 )",
            "{\"answer\":\"查到了\"}","{\"name\":\"甲\",\"age\":25}","[{\"sku\":\"a\"}]","`<tool_call>`"})
    void preserveOrdinaryText(String raw) {
        assertEquals(raw,pieces(raw).text());
        assertEquals(raw,pieces(raw.chars().mapToObj(i->String.valueOf((char)i)).toArray(String[]::new)).text());
    }
    @ParameterizedTest @ValueSource(strings={"<tool_c","<tool_call>{","<function=lookup><parameter=x>内容</function>",
            "<invoke name='lookup'>","<｜DSML｜ parameter name=\"x\">甲","</｜DSML｜ calls>","<previous_tool_call>",
            "<tool_call>{\"name\":\"lookup\",\"arguments\":{}}</tool_ca","</parameter>"})
    void truncatedOrOrphanMarkerNeverLeaks(String raw) {
        var out = new ArrayList<String>();
        var stream=chat(out);
        assertThrows(Failure.class,()->{
            for (char c:raw.toCharArray()) stream.acceptData(delta(String.valueOf(c)));
            end(stream);
        });
        assertTrue(out.isEmpty());
        assertThrows(IllegalStateException.class,stream::finish);
    }
    @Test void unmappedAndInvalidArguments() {
        assertEquals(Code.UNLISTED_TOOL,assertThrows(Failure.class,()->pieces(CALL.replace("lookup","not_registered"))).code());
        assertEquals(Code.BAD_ARGUMENTS,assertThrows(Failure.class,()->pieces(XML.replace("</function>",
                "<parameter=x>乙</parameter></function>"))).code());
    }
    @Test void toolDisabledDoesNotMangleLiterature() {
        var stream = new ToolCallStream(Protocol.CHAT,Set.of(),ignored->{});
        stream.acceptData(delta(CALL));
        assertEquals(CALL,end(stream).text());
    }
}
