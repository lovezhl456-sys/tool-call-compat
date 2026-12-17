package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import static dev.toolcall.compat.ToolCallStream.*;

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

    private static void check(JsonNode value, JsonNode schema, int depth) {
        if (depth > 96) throw fail(Code.LIMIT);
        if (schema.isBoolean()) {
            if (!schema.booleanValue()) throw fail(Code.BAD_ARGUMENTS);
            return;
        }
        var type = schema.path("type");
        if (type.isArray()) {
            if (type.valueStream().noneMatch(t -> matches(value, t.asText()))) throw fail(Code.BAD_ARGUMENTS);
        } else if (type.isTextual() && !matches(value, type.asText())) throw fail(Code.BAD_ARGUMENTS);
        if (schema.has("const") && !equal(value, schema.get("const"))) throw fail(Code.BAD_ARGUMENTS);
        if (schema.path("enum").isArray() && schema.get("enum").valueStream().noneMatch(v -> equal(value,v)))
            throw fail(Code.BAD_ARGUMENTS);
        if (value.isObject()) {
            for (var key : schema.path("required"))
                if (!value.has(key.asText())) throw fail(Code.BAD_ARGUMENTS);
            for (var field : value.properties()) {
                JsonNode child = schema.path("properties").get(field.getKey());
                if (child == null && !schema.has("patternProperties")) child = schema.get("additionalProperties");
                if (child != null) check(field.getValue(), child, depth + 1);
            }
        } else if (value.isArray()) {
            size(value.size(), schema, "minItems", "maxItems");
            if (schema.has("items") && !schema.has("prefixItems"))
                for (var item : value) check(item, schema.get("items"), depth + 1);
        } else if (value.isTextual()) {
            String s = value.textValue();
            size(s.codePointCount(0, s.length()), schema, "minLength", "maxLength");
        } else if (value.isNumber()) {
            var n = value.decimalValue();
            if ((schema.path("minimum").isNumber() && n.compareTo(schema.get("minimum").decimalValue()) < 0)
                    || (schema.path("maximum").isNumber() && n.compareTo(schema.get("maximum").decimalValue()) > 0))
                throw fail(Code.BAD_ARGUMENTS);
        }
    }

    private static void size(int n, JsonNode schema, String min, String max) {
        if (n < schema.path(min).asLong(0) || n > schema.path(max).asLong(Long.MAX_VALUE))
            throw fail(Code.BAD_ARGUMENTS);
    }

    private static boolean equal(JsonNode a, JsonNode b) {
        return a.isNumber() && b.isNumber() ? a.decimalValue().compareTo(b.decimalValue()) == 0 : a.equals(b);
    }

    private static boolean matches(JsonNode value, String type) {
        return switch (type) {
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "string" -> value.isTextual();
            case "boolean" -> value.isBoolean();
            case "integer" -> value.isNumber() && value.decimalValue().stripTrailingZeros().scale() <= 0;
            case "number" -> value.isNumber();
            case "null" -> value.isNull();
            default -> false;
        };
    }
}
