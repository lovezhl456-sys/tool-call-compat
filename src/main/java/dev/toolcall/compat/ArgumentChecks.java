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

    /**
     * 派发前的可选增强检查。可在模型请求前先排除无法在本地可靠校验的约束。
     * 不访问外部资源，遇到不支持的 Schema 抛出 UNSUPPORTED_SCHEMA。
     */
    public static void checkDispatchSchema(JsonNode schema) {
        new DispatchSchema(schema);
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

        checkLocal(value, schema, false);
        if (value.isObject()) checkObject(value, schema, depth);
        if (value.isArray() && schema.has("items") && !schema.has("prefixItems")) {
            for (var item : value) check(item, schema.get("items"), depth + 1);
        }
    }

    // 只校验当前值。旧入口与增强入口复用相同的类型、必填、长度及数值边界。
    static void checkLocal(JsonNode value, JsonNode schema, boolean dispatch) {
        checkTypeAndValues(value, schema, dispatch);
        if (value.isObject()) {
            for (JsonNode key : schema.path("required")) {
                if (!value.has(key.asText())) throw fail(Code.BAD_ARGUMENTS);
            }
        } else if (value.isArray()) {
            checkSize(value.size(), schema, "minItems", "maxItems");
        } else if (value.isTextual()) {
            String text = value.textValue();
            checkSize(text.codePointCount(0, text.length()), schema, "minLength", "maxLength");
        } else if (value.isNumber()) {
            checkNumber(value, schema);
        }
    }

    private static void checkTypeAndValues(JsonNode value, JsonNode schema, boolean dispatch) {
        JsonNode type = schema.path("type");
        if (type.isArray()) {
            if (type.valueStream().noneMatch(t -> matches(value, t.asText()))) throw fail(Code.BAD_ARGUMENTS);
        } else if (type.isTextual() && !matches(value, type.asText())) {
            throw fail(Code.BAD_ARGUMENTS);
        }
        if (schema.has("const") && !equal(value, schema.get("const"), dispatch)) throw fail(Code.BAD_ARGUMENTS);
        JsonNode options = schema.path("enum");
        if (options.isArray() && options.valueStream().noneMatch(option -> equal(value, option, dispatch))) {
            throw fail(Code.BAD_ARGUMENTS);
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

    private static void checkNumber(JsonNode value, JsonNode schema) {
        var number = value.decimalValue();
        var minimum = schema.path("minimum");
        var maximum = schema.path("maximum");
        if (minimum.isNumber() && number.compareTo(minimum.decimalValue()) < 0) throw fail(Code.BAD_ARGUMENTS);
        if (maximum.isNumber() && number.compareTo(maximum.decimalValue()) > 0) throw fail(Code.BAD_ARGUMENTS);
    }

    static void checkSize(int size, JsonNode schema, String min, String max) {
        if (size < schema.path(min).asLong(0) || size > schema.path(max).asLong(Long.MAX_VALUE)) {
            throw fail(Code.BAD_ARGUMENTS);
        }
    }

    static boolean equal(JsonNode a, JsonNode b, boolean dispatch) {
        if (dispatch && a.isContainerNode()) {
            return a.equals((x, y) -> equal(x, y, false) ? 0 : 1, b);
        }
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
