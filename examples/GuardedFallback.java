import dev.toolcall.compat.ToolCallStream;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static dev.toolcall.compat.ToolCallStream.*;

/**
 * 离线调用方示例。两个文件模拟同一用户请求在不同模型上的 Chat SSE 响应。
 * 不需要网络或密钥，不执行工具。只打印来源、阻断原因和终态。
 */
class GuardedFallback {
    private static Result readAttempt(Path response) throws IOException {
        // 示例不转发暂定正文。每次尝试独立解析，调用方负责关闭输入流。
        var stream = ToolCallStream.guarded(Protocol.CHAT, Set.of("lookup"), ignored -> {});
        try (var input = Files.newInputStream(response)) {
            return stream.readSse(input);
        }
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 2) throw new IllegalArgumentException("用法为 GuardedFallback primary.sse backup.sse");
        try {
            var result = readAttempt(Path.of(args[0]));
            System.out.println("PRIMARY " + result.kind());
            return;
        } catch (BlockedText blocked) {
            System.out.println("PRIMARY BLOCKED " + blocked.reason());
        }

        // 这里没有外发文字或业务操作。真实调用须先作废旧尝试，检查取消、预算和业务状态。
        // 只用已确认的上下文重新请求一次。协议错误、拒绝和 I/O 异常不走此分支。
        try {
            var result = readAttempt(Path.of(args[1]));
            // 即使是 NATIVE，仍需独立验证授权、参数和幂等性。
            System.out.println("BACKUP " + result.kind());
        } catch (BlockedText blocked) {
            System.out.println("BACKUP BLOCKED " + blocked.reason() + " STOP");
        }
    }
}
