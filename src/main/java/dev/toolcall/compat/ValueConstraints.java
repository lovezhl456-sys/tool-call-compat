package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;

import static dev.toolcall.compat.ToolCallStream.Code;
import static dev.toolcall.compat.ToolCallStream.Failure.fail;

/** 不遍历子 Schema。递归方式和受支持的关键词由各入口决定。 */
final class ValueConstraints {
    private ValueConstraints() {}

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
