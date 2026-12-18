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
        if (depth > Json.MAX_DEPTH) throw fail(Code.LIMIT);
        if (schema.isBoolean()) {
            if (!schema.booleanValue()) throw fail(Code.BAD_ARGUMENTS);
            return;
        }

        checkTypeAndValues(value, schema);
        if (value.isObject()) {
            checkObject(value, schema, depth);
        } else if (value.isArray()) {
            checkArray(value, schema, depth);
        } else if (value.isTextual()) {
            String text = value.textValue();
            checkSize(text.codePointCount(0, text.length()), schema, "minLength", "maxLength");
        } else if (value.isNumber()) {
            checkNumber(value, schema);
        }
    }

    private static void checkTypeAndValues(JsonNode value, JsonNode schema) {
        JsonNode type = schema.path("type");
        if (type.isArray()) {
            if (type.valueStream().noneMatch(t -> matches(value, t.asText()))) throw fail(Code.BAD_ARGUMENTS);
        } else if (type.isTextual() && !matches(value, type.asText())) {
            throw fail(Code.BAD_ARGUMENTS);
        }
        if (schema.has("const") && !equal(value, schema.get("const"))) throw fail(Code.BAD_ARGUMENTS);
        JsonNode options = schema.path("enum");
        if (options.isArray() && options.valueStream().noneMatch(option -> equal(value, option))) {
            throw fail(Code.BAD_ARGUMENTS);
        }
    }

    private static void checkObject(JsonNode value, JsonNode schema, int depth) {
        for (JsonNode key : schema.path("required")) {
            if (!value.has(key.asText())) throw fail(Code.BAD_ARGUMENTS);
        }
        for (var field : value.properties()) {
            JsonNode child = schema.path("properties").get(field.getKey());
            // 未解析 patternProperties 时，不能断定一个字段属于 additionalProperties。
            if (child == null && !schema.has("patternProperties")) child = schema.get("additionalProperties");
            if (child != null) check(field.getValue(), child, depth + 1);
        }
    }

    private static void checkArray(JsonNode value, JsonNode schema, int depth) {
        checkSize(value.size(), schema, "minItems", "maxItems");
        if (!schema.has("items") || schema.has("prefixItems")) return;
        for (JsonNode item : value) check(item, schema.get("items"), depth + 1);
    }

    private static void checkNumber(JsonNode value, JsonNode schema) {
        var number = value.decimalValue();
        var minimum = schema.path("minimum");
        var maximum = schema.path("maximum");
        if (minimum.isNumber() && number.compareTo(minimum.decimalValue()) < 0) throw fail(Code.BAD_ARGUMENTS);
        if (maximum.isNumber() && number.compareTo(maximum.decimalValue()) > 0) throw fail(Code.BAD_ARGUMENTS);
    }

    private static void checkSize(int size, JsonNode schema, String min, String max) {
        if (size < schema.path(min).asLong(0) || size > schema.path(max).asLong(Long.MAX_VALUE)) {
            throw fail(Code.BAD_ARGUMENTS);
        }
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
