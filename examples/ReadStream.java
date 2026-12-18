import com.fasterxml.jackson.databind.ObjectMapper;
import dev.toolcall.compat.ArgumentChecks;
import dev.toolcall.compat.ToolCallStream;

import java.io.IOException;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 从标准输入读取 SSE，默认只显示结果类别和调用数量。
 * 传入 --show-text 会原样打印可展示的正文，仅用于合成数据。
 */
class ReadStream {
    private static final String LOOKUP_SCHEMA = """
            {
              "type": "object",
              "properties": {"id": {"type": "string"}},
              "required": ["id"],
              "additionalProperties": false
            }
            """;

    public static void main(String[] args) throws IOException {
        if (args.length > 2 || (args.length == 2 && !"--show-text".equals(args[1]))) {
            throw usage();
        }
        var protocol = switch (args.length == 0 ? "chat" : args[0]) {
            case "chat" -> ToolCallStream.Protocol.CHAT;
            case "responses" -> ToolCallStream.Protocol.RESPONSES;
            default -> throw usage();
        };

        boolean showText = args.length == 2;
        Consumer<String> onText = showText ? System.out::print : ignored -> {};
        var stream = new ToolCallStream(protocol, Set.of("lookup"), onText);
        var result = stream.readSse(System.in);
        if (showText) System.out.println();

        switch (result.kind()) {
            case TEXT -> System.out.println("TEXT");
            case REVIEW -> System.out.println("REVIEW count=" + result.candidates().size());
            case NATIVE -> {
                var schema = new ObjectMapper().readTree(LOOKUP_SCHEMA);
                for (var call : result.calls()) {
                    ArgumentChecks.validate(call.arguments(), schema);
                }
                // 这里不执行工具。业务方还须检查整批调用的权限、完整参数约束及幂等性。
                System.out.println("NATIVE count=" + result.calls().size());
            }
        }
    }

    private static IllegalArgumentException usage() {
        return new IllegalArgumentException("用法为 ReadStream chat|responses [--show-text]");
    }
}
