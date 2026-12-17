package dev.toolcall.compat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.*;

class ResponsesTest {
    private final List<String> shown=new ArrayList<>();
    private ToolCallStream stream(){return new ToolCallStream(Protocol.RESPONSES,Set.of("lookup"),shown::add);}

    private static ObjectNode event(String name,int index){
        return Json.obj().put("type","response."+name).put("output_index",index);
    }
    private static ObjectNode call(String id, String args){
        return Json.obj().put("type","function_call").put("name","lookup").put("arguments",args)
                .put("id","fc_"+id).put("call_id","call_"+id);
    }
    private static ObjectNode message(String s) {
        var o=Json.obj().put("type","message").put("role","assistant").put("id","msg");
        o.putArray("content").addObject().put("type","output_text").put("text",s);
        return o;
    }
    private static ObjectNode response(ObjectNode... items) {
        var o=Json.obj().put("id","resp").put("status","completed");
        var out=o.putArray("output");
        for(var item:items)out.add(item);
        return o;
    }
    private static String completed(ObjectNode... items) {
        return event("completed",0).set("response",response(items)).toString();
    }

    @Test void parallelAndDoneWithoutName() {
        var stream=stream();
        for(int n=0;n<2;n++)
            stream.acceptData(event("output_item.added",n).set("item",call(""+n,"")).toString());
        for(int n=1;n>=0;n--) {
            for(String s:List.of("{","}"))
                stream.acceptData(event("function_call_arguments.delta",n).put("item_id","fc_"+n).put("delta",s).toString());
            stream.acceptData(event("function_call_arguments.done",n).put("item_id","fc_"+n).put("arguments","{}").toString());
            stream.acceptData(event("output_item.done",n).set("item",call(""+n,"{}")).toString());
        }
        stream.acceptData(completed(call("0","{}"),call("1","{}")));
        var r=stream.finish();
        assertEquals(List.of("call_0","call_1"),r.calls().stream().map(Call::id).toList());
        assertEquals("{}",r.calls().getFirst().arguments());
    }

    @Test void neverDispatchOnDoneAloneOrConflict() {
        var s=stream();
        s.acceptData(event("function_call_arguments.done",0).put("arguments","{}").toString());
        assertThrows(Failure.class,s::finish);
        var another=stream();
        another.acceptData(event("function_call_arguments.done",0).put("arguments","{}").toString());
        another.acceptData(completed(call("0","{\"x\":2}")));
        assertThrows(Failure.class,another::finish);
    }

    @Test void reasoningIsOpaqueAndNeverEmitted() {
        var s=stream();
        String text="好。"+ContentTest.CALL;
        s.acceptData(event("output_text.delta",1).put("content_index",0).put("delta",text).toString());
        assertEquals(List.of("好。"),shown);
        s.acceptData(completed(Json.obj().put("type","reasoning").put("encrypted_content","opaque"),
                message(text),call("1","{\"x\":\"甲\"}")));
        var r=s.finish();
        assertTrue(r.responseJson().contains("opaque"));
        assertFalse(r.responseJson().contains("<tool_call>"));
        assertEquals(Kind.NATIVE,r.kind());
    }

    @Test void statusBlockAndItemConflict() {
        for (String state:List.of("failed","incomplete","cancelled"))
            assertThrows(Failure.class,()->stream().acceptData(event(state,0).toString()));
        var s=stream();
        s.acceptData(event("output_item.done",0).set("item",message("literal")).toString());
        s.acceptData(completed(message("rewritten"),call("1","{}")));
        assertThrows(Failure.class,s::finish);
    }

    @Test void partRefusal() {
        var s=stream();
        var event=event("content_part.added",0).put("content_index",0);
        event.putObject("part").put("type","refusal");
        assertEquals(Code.REFUSAL,assertThrows(Failure.class,()->s.acceptData(event.toString())).code());
    }
}
