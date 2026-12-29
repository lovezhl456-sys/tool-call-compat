import com.fasterxml.jackson.databind.ObjectMapper;
import dev.toolcall.compat.ArgumentChecks;
import dev.toolcall.compat.DispatchChecks;
import dev.toolcall.compat.ToolCallStream;

import java.io.ObjectStreamClass;
import java.util.Map;

/** 只用旧版公开 API 编译。替换运行时 JAR 后，合法输入和拒绝原因都必须保持一致。 */
public class DispatchConsumer {
    public static void main(String[] args) throws Exception {
        // 用旧调用方同时核对异常的序列化标识，单看公开方法签名无法发现它的变化。
        long serialId = ObjectStreamClass.lookup(ToolCallStream.Failure.class).getSerialVersionUID();
        if (serialId != -7316810118993127258L) throw new AssertionError("Failure 序列化标识变化");
        var mapper = new ObjectMapper();
        var schema = mapper.readTree("""
                {"type":"object","required":["id","amount"],"additionalProperties":false,
                 "properties":{"id":{"type":"string"},"amount":{"type":"number","multipleOf":0.01}}}
                """);
        ArgumentChecks.checkDispatchSchema(schema);
        var valid = ArgumentChecks.validateForDispatch("""
                {"id":"0007","amount":1.23}
                """, schema);
        DispatchChecks.checkArguments(valid, Map.of("/id", mapper.readTree("\"0007\"")));
        var wrongId = mapper.readTree("\"7\"");
        requireRejection(() -> DispatchChecks.checkArguments(valid, Map.of("/id", wrongId)));
        requireRejection(() -> ArgumentChecks.validateForDispatch("""
                {"id":"0007","amount":1.234}
                """, schema));
        System.out.println("dispatch OK");
    }

    private static void requireRejection(Runnable operation) {
        try {
            operation.run();
        } catch (ToolCallStream.Failure failure) {
            if (failure.code() != ToolCallStream.Code.BAD_ARGUMENTS) throw failure;
            return;
        }
        throw new AssertionError("派发前漏掉了不合规参数");
    }
}
