package dev.toolcall.compat;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** 共享的合成请求与终态。只在本包的测试中构造协议片段，不提供执行器。 */
final class StreamFixtures {
    private StreamFixtures() {}

    static final String CALL = "<tool_call>{\"name\":\"lookup\",\"arguments\":{\"x\":\"甲\"}}</tool_call>";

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

    static Result completeResponse(ToolCallStream stream, String text) {
        var event = Json.obj().put("type", "response.completed");
        event.putObject("response").put("status", "completed").putArray("output")
                .addObject().put("type", "message").put("role", "assistant")
                .putArray("content").addObject().put("type", "output_text").put("text", text);
        stream.acceptData(event.toString());
        return stream.finish();
    }
}
