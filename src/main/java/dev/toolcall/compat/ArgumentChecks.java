package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import static dev.toolcall.compat.ToolCallStream.*;
import static dev.toolcall.compat.ToolCallStream.Failure.fail;

/**
 * 工具输入的常用结构约束。接受调用者登记的可信 Schema，不请求外部引用。
 * 不支持的关键词交给完整的 JSON Schema 验证器或工具服务执行前校验。
 */
public final class ArgumentChecks {
    private ArgumentChecks() {}

    public static ObjectNode validate(String arguments, JsonNode schema) {
        var value = Json.arguments(arguments);
        check(value, schema, 0);
        return value;
    }

    /**
     * 派发前的可选增强检查。可在模型请求前先排除无法在本地可靠校验的约束。
     * 不访问外部资源，遇到不支持的 Schema 抛出 UNSUPPORTED_SCHEMA。
     */
    public static void checkDispatchSchema(JsonNode schema) {
        new SchemaDefinition(schema);
    }

    /** 先检查整个 Schema，再验证单次原生调用的参数。原有 validate 的语义保持不变。 */
    public static ObjectNode validateForDispatch(String arguments, JsonNode schema) {
        if (arguments == null) throw fail(Code.BAD_ARGUMENTS);
        var value = Json.arguments(arguments);
        new DispatchSchema(schema).validate(value);
        return value;
    }

    private static void check(JsonNode value, JsonNode schema, int depth) {
        if (depth > Json.MAX_DEPTH) throw fail(Code.LIMIT);
        if (schema.isBoolean()) {
            if (!schema.booleanValue()) throw fail(Code.BAD_ARGUMENTS);
            return;
        }

        ValueConstraints.checkLocal(value, schema, false);
        if (value.isObject()) checkObject(value, schema, depth);
        if (value.isArray() && schema.has("items") && !schema.has("prefixItems")) {
            for (var item : value) check(item, schema.get("items"), depth + 1);
        }
    }

    private static void checkObject(JsonNode value, JsonNode schema, int depth) {
        for (var field : value.properties()) {
            JsonNode child = schema.path("properties").get(field.getKey());
            // 未解析 patternProperties 时，不能断定一个字段属于 additionalProperties。
            if (child == null && !schema.has("patternProperties")) child = schema.get("additionalProperties");
            if (child != null) check(field.getValue(), child, depth + 1);
        }
    }
}
