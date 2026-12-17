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

import static dev.toolcall.compat.ContentTest.*;
import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.*;

class ProtocolTest {
    private static final String STOP = "{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}";
    private static final String TOOLS = STOP.replace("stop","tool_calls");

    private static ObjectNode part(int i, String id, String name, String args) {
        var p = Json.obj().put("index", i).put("id",id).put("type","function");
        p.putObject("function").put("name",name).put("arguments",args);
        return p;
    }
    private static String frame(ObjectNode... parts) {
        var root=Json.obj();
        var array=root.putArray("choices").addObject().put("index",0).putObject("delta").putArray("tool_calls");
        for (var p:parts) array.add(p);
        return root.toString();
    }
    private static ToolCallStream session(String... frames) {
        var stream=chat(new ArrayList<>());
        for (String data:frames) stream.acceptData(data);
        return stream;
    }
    private static Result nativeResult(String... frames) {
        var stream=session(frames);
        stream.acceptData(TOOLS);
        stream.acceptData("[DONE]");
        return stream.finish();
    }

    @Test void interleavedStreamingAndUsage() {
        var stream=session(frame(part(0,"A","lookup","{\"x\":"),part(1,"B","echo","{")),
                frame(part(1,"",null,"}")),frame(part(0,null,null,"1}")),TOOLS,
                "{\"choices\":[],\"usage\":{\"total_tokens\":9}}", "[DONE]");
        Result r=stream.finish();
        assertEquals(List.of("A","B"),r.calls().stream().map(Call::id).toList());
        assertEquals("{\"x\":1}",r.calls().getFirst().arguments());
        assertEquals(Set.of(Notice.EMPTY_DELTA_ID),r.notices());
        assertTrue(r.responseJson().contains("\"total_tokens\":9"));
        assertThrows(IllegalStateException.class,stream::finish);
    }

    @Test void streamingNameAndImplicitIndex() {
        var first=part(0,"A","look","{");
        var last=part(0,null,"up","}");
        first.remove("index");
        last.remove("index");
        var r=nativeResult(frame(first),frame(last));
        assertEquals("lookup",r.calls().getFirst().name());
        assertTrue(r.notices().contains(Notice.IMPLICIT_INDEX));
    }

    @Test void choiceIsolationAndIdentityConflicts() {
        var a=frame(part(0,"a","lookup","{"));
        for (String conflicting:List.of(frame(part(0,"b","lookup","}")),frame(part(0,"a","echo","}")),
                "{\"choices\":[{\"index\":1,\"delta\":{}}]}","{\"choices\":[{},{}]}")) {
            assertThrows(Failure.class,()->session(a,conflicting));
        }
        assertThrows(Failure.class,()->nativeResult(frame(part(0,"a","echo","{}"),part(1,"a","echo","{}"))));
        assertThrows(Failure.class,()->nativeResult(frame(part(1,"a","echo","{}"))));
        assertThrows(Failure.class,()->nativeResult(frame(part(0,"","echo","{}"))));
        assertThrows(Failure.class,()->nativeResult(frame(part(0,"a",null,"{}"))));
        assertThrows(Failure.class,()->nativeResult(frame(part(0,"a","unregistered","{}"))));
    }

    @Test void stopWithValidNativeCallsIsNotLost() {
        var result=end(session(frame(part(0,"a","echo","{}"))));
        assertEquals(Kind.NATIVE,result.kind());
        assertEquals(Set.of(Notice.STOP_WITH_CALLS),result.notices());
        assertTrue(result.responseJson().contains("\"finish_reason\":\"tool_calls\""));
    }

    @Test void exactMirrorOnlyDispatchedViaNative() {
        String nativeFrame=frame(part(0,"a","lookup","{ \"x\" : \"甲\" }"));
        var r=nativeResult(delta("开始"+CALL+"结束"),nativeFrame);
        assertEquals(Kind.NATIVE, r.kind());
        assertEquals(1,r.calls().size());
        assertEquals(1,r.candidates().size());
        assertEquals("开始结束",r.text());
        assertTrue(r.notices().contains(Notice.MIRRORED_TEXT));
        assertFalse(r.responseJson().contains("<tool_call>"));
        assertThrows(Failure.class,()->nativeResult(delta(CALL+CALL),nativeFrame));
        assertThrows(Failure.class,()->nativeResult(nativeFrame, delta(CALL.replace("甲","乙"))));
    }

    @ParameterizedTest @ValueSource(strings={"","{","not-json","{} {}","[]","null","{\"x\":1,\"x\":2}", "{\"x\":\"\\ud800\"}"})
    void strictArguments(String args) {
        assertThrows(Failure.class,()->nativeResult(frame(part(0,"a","echo",args))));
    }

    @Test void explicitTerminalAndRefusal() {
        assertThrows(Failure.class,()->session(STOP).finish());
        assertThrows(Failure.class,()->session("[DONE]"));
        assertThrows(Failure.class,()->session(TOOLS,"[DONE]").finish());
        assertThrows(Failure.class,()->session(STOP,"[DONE]",delta("late")));
        assertThrows(Failure.class,()->session(STOP.replace("\"stop\"","\"length\"")));
        assertThrows(Failure.class,()->session("{\"error\":{\"message\":\"x\"}}"));
        assertThrows(Failure.class,()->session("{\"choices\":[{\"delta\":{\"refusal\":\"no\"}}]}"));
        assertThrows(Failure.class,()->session("{\"choices\":[],\"choices\":[]}"));
    }

    @Test void byteAtATimeAndMultilineEvent() throws IOException {
        String s="\uFEFF: ping\r\n\r\nid: a\r\ndata: {\"choices\":\r\ndata: [{\"delta\":{\"content\":\"你好🙂\"}}]}\r\n\r\n"
                +"data:"+STOP+"\r\rdata: [DONE]\n\n";
        var in=new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8)){
            @Override public synchronized int read(byte[] b,int off,int len){return super.read(b,off,Math.min(1,len));}
        };
        assertEquals("你好🙂",session().readSse(in).text());
    }

    @Test void doesNotReadAfterTerminal() throws IOException {
        String s=": keepalive\n\ndata:\n\ndata: "+delta("首字")+"\n\ndata: "+STOP+"\n\ndata: [DONE]\n\n";
        var in=new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8)) {
            @Override public synchronized int read(byte[] b,int off,int len) {
                if (available()==0) throw new AssertionError("终态后仍在等待断开");
                return super.read(b,off,len);
            }
        };
        assertEquals("首字",session().readSse(in).text());
    }

    @Test void independentConfirmationRequiresSameOrderAndCompleteArguments() {
        var a=new Candidate("xml","lookup","{\"a\":1,\"b\":2}");
        var b=new Candidate("xml","echo","{}");
        var first=new Call("c1","lookup","{\"b\":2,\"a\":1}");
        var second=new Call("c2","echo","{}");
        assertTrue(ToolCallStream.matches(List.of(a,b),List.of(first,second)));
        assertFalse(ToolCallStream.matches(List.of(a,b),List.of(second,first)));
        assertFalse(ToolCallStream.matches(List.of(a,b),List.of(first)));
        assertFalse(ToolCallStream.matches(List.of(a),List.of(new Call("c","lookup","{\"a\":1}"))));
        assertFalse(ToolCallStream.matches(List.of(),List.of()));
    }

    @Test void malformedOrTruncatedWire() {
        assertThrows(Failure.class,()->session().readSse(new ByteArrayInputStream(new byte[]{-64,10})));
        var truncated=("data: "+STOP+"\n\ndata: [DONE]\n").getBytes(StandardCharsets.UTF_8);
        assertThrows(Failure.class,()->session().readSse(new ByteArrayInputStream(truncated)));
    }

    @Test void boundedInputAndNoCredentialEcho() {
        String secret="private-field-123";
        var limit = new ToolCallStream(Protocol.CHAT,Set.of("echo"),s->{}, new Limits(512,10,2));
        var error=assertThrows(Failure.class,()->limit.acceptData(delta("<tool_call>"+secret)));
        assertEquals(Code.LIMIT,error.code());
        assertFalse(error.toString().contains(secret));
        var result=nativeResult(frame(part(0,"a","echo","{\"text\":\""+secret+"\"}")));
        assertFalse((result.toString()+result.calls()).contains(secret));
        assertThrows(Failure.class,()->session().acceptData(" ".repeat(1048577)));
    }

    @Test void commonInputConstraints() {
        var schema=Json.object("""
                {"type":"object","required":["qty"],"additionalProperties":false,
                  "properties":{"qty":{"type":"integer","minimum":1,"maximum":10},
                    "tags":{"type":"array","items":{"type":["string","null"],"enum":["x",null]}}}}
                """,Code.PROTOCOL);
        assertDoesNotThrow(()->ArgumentChecks.validate("{\"qty\":2,\"tags\":[null,\"x\"]}",schema));
        for (var arg:List.of("{}","{\"qty\":\"2\"}","{\"qty\":1.01}","{\"qty\":11}",
                "{\"qty\":2,\"tags\":[\"y\"]}","{\"qty\":1,\"extra\":true}"))
            assertThrows(Failure.class,()->ArgumentChecks.validate(arg,schema));
    }

    @Test void requestsDoNotShareState() throws Exception {
        try (var threads=Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = java.util.stream.IntStream.range(0,128).mapToObj(n ->
                    threads.submit(()->pieces("a"+n+"<to",CALL.substring(3),"z").text())).toList();
            for(int n=0;n<futures.size();n++) assertEquals("a"+n+"z",futures.get(n).get());
        }
    }
}
