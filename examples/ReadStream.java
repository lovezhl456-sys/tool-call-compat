import dev.toolcall.compat.ToolCallStream;
import dev.toolcall.compat.ArgumentChecks;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Set;

/**
 * 从标准输入读 SSE，只展示清洗后的正文和工具类型，不发起网络请求。
 * 此例只登记 lookup，真实项目应从本次请求的 tools 里取得名单和 Schema。
 */
class ReadStream {
    public static void main(String[] args) throws Exception {
        var protocol = args.length == 1 && args[0].equals("responses")
                ? ToolCallStream.Protocol.RESPONSES : ToolCallStream.Protocol.CHAT;
        var adapter = new ToolCallStream(protocol, Set.of("lookup"), System.out::print);
        var result = adapter.readSse(System.in);
        System.out.println();
        var schema = new ObjectMapper().readTree("""
                {"type":"object","properties":{"id":{"type":"string"}},"required":["id"],"additionalProperties":false}
                """);
        switch (result.kind()) {
            case TEXT -> System.out.println("TEXT");
            case NATIVE -> {
                for (var call : result.calls()) ArgumentChecks.validate(call.arguments(), schema);
                System.out.println("NATIVE count=" + result.calls().size());
                // 在所有调用通过业务授权、完整 Schema 检查及幂等检查后才可派发。
            }
            case REVIEW -> System.out.println("REVIEW count=" + result.candidates().size());
        }
    }
}
