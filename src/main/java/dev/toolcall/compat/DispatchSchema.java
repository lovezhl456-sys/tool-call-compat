package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.math.BigDecimal;

import static dev.toolcall.compat.ToolCallStream.*;
import static dev.toolcall.compat.ToolCallStream.Failure.fail;

/** 只匹配已通过定义预检的 Schema。每个实例只用于一次参数校验。 */
final class DispatchSchema {
    private final SchemaDefinition definition;

    DispatchSchema(JsonNode root) {
        definition = new SchemaDefinition(root);
    }

    void validate(JsonNode value) {
        check(value, definition.resolve("#"), 0);
    }

    private boolean matches(JsonNode value, JsonNode branch, int depth) {
        try {
            check(value, branch, depth);
            return true;
        } catch (Failure failure) {
            if (failure.code() != Code.BAD_ARGUMENTS) throw failure;
            return false;
        }
    }

    private void check(JsonNode value, JsonNode schema, int depth) {
        definition.visit(depth);
        if (schema.isBoolean()) {
            if (!schema.booleanValue()) throw fail(Code.BAD_ARGUMENTS);
            return;
        }
        definition.charge(schema.path("required").size() + schema.path("enum").size());
        ValueConstraints.checkLocal(value, schema, true);
        checkBranches(value, schema, depth);
        if (value.isObject()) {
            checkObject(value, schema, depth);
        } else if (value.isArray()) {
            checkItems(value, schema, depth);
        } else if (value.isTextual() && schema.has("pattern")) {
            if (!definition.matchesPattern(schema.get("pattern").asText(), value.textValue())) {
                throw fail(Code.BAD_ARGUMENTS);
            }
        } else if (value.isNumber()) {
            checkNumber(value.decimalValue(), schema);
        }
    }

    private void checkBranches(JsonNode value, JsonNode schema, int depth) {
        if (schema.has("$ref")) check(value, definition.resolve(schema.get("$ref").asText()), depth + 1);
        for (var name : SchemaDefinition.GROUPS) {
            if (!schema.has(name)) continue;
            int count = 0;
            for (var branch : schema.get(name)) {
                if (matches(value, branch, depth + 1)) {
                    count++;
                    if (name.equals("anyOf")) break;
                } else if (name.equals("allOf")) throw fail(Code.BAD_ARGUMENTS);
            }
            if (count == 0 || name.equals("oneOf") && count != 1) throw fail(Code.BAD_ARGUMENTS);
        }
        if (schema.has("not") && matches(value, schema.get("not"), depth + 1)) throw fail(Code.BAD_ARGUMENTS);
        // 条件只影响同一层的分支。预算耗尽不能当作条件不匹配而进入 else。
        if (schema.has("if") && (schema.has("then") || schema.has("else"))) {
            var selected = schema.get(matches(value, schema.get("if"), depth + 1) ? "then" : "else");
            if (selected != null) check(value, selected, depth + 1);
        }
    }

    private void checkObject(JsonNode value, JsonNode schema, int depth) {
        ValueConstraints.checkSize(value.size(), schema, "minProperties", "maxProperties");
        for (var entry : value.properties()) {
            definition.charge(1);
            String name = entry.getKey();
            if (schema.has("propertyNames")) check(TextNode.valueOf(name), schema.get("propertyNames"), depth + 1);
            var required = schema.path("dependentRequired").path(name);
            definition.charge(required.size());
            for (var field : required) if (!value.has(field.textValue())) throw fail(Code.BAD_ARGUMENTS);
            JsonNode dependent = schema.path("dependentSchemas").get(name);
            if (dependent != null) check(value, dependent, depth + 1);
            JsonNode child = schema.path("properties").get(name);
            boolean matched = child != null;
            if (child != null) check(entry.getValue(), child, depth + 1);
            for (var rule : schema.path("patternProperties").properties()) {
                definition.charge(1);
                if (!definition.matchesPattern(rule.getKey(), name)) continue;
                matched = true;
                check(entry.getValue(), rule.getValue(), depth + 1);
            }
            if (!matched && schema.has("additionalProperties")) {
                check(entry.getValue(), schema.get("additionalProperties"), depth + 1);
            }
        }
    }

    private void checkNumber(BigDecimal number, JsonNode schema) {
        if (schema.has("multipleOf")) checkMultiple(number, schema.get("multipleOf").decimalValue());
        var lower = schema.get("exclusiveMinimum");
        var upper = schema.get("exclusiveMaximum");
        if (lower != null && number.compareTo(lower.decimalValue()) <= 0) throw fail(Code.BAD_ARGUMENTS);
        if (upper != null && number.compareTo(upper.decimalValue()) >= 0) throw fail(Code.BAD_ARGUMENTS);
    }

    private void checkMultiple(BigDecimal number, BigDecimal step) {
        if (!SchemaDefinition.boundedDecimal(number)) throw fail(Code.LIMIT);
        definition.charge(number.precision() + step.precision() + Math.abs(number.scale() - step.scale()));
        if (number.remainder(step).signum() != 0) throw fail(Code.BAD_ARGUMENTS);
    }

    private void checkItems(JsonNode value, JsonNode schema, int depth) {
        boolean unique = schema.path("uniqueItems").asBoolean(false);
        JsonNode contains = schema.get("contains");
        int count = 0;
        for (int i = 0; i < value.size(); i++) {
            definition.charge(1);
            JsonNode child = schema.path("prefixItems").get(i);
            if (child == null) child = schema.get("items");
            if (child != null) check(value.get(i), child, depth + 1);
            if (contains != null && matches(value.get(i), contains, depth + 1)) count++;
            if (unique) {
                definition.charge(i);
                for (int j = 0; j < i; j++) {
                    if (ValueConstraints.equal(value.get(i), value.get(j), true)) throw fail(Code.BAD_ARGUMENTS);
                }
            }
        }
        if (contains != null && (count < schema.path("minContains").asLong(1)
                || count > schema.path("maxContains").asLong(Long.MAX_VALUE))) throw fail(Code.BAD_ARGUMENTS);
    }
}
