package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static dev.toolcall.compat.ArgumentChecks.*;
import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.*;

class DispatchSchemaTest {
    private static JsonNode schema(String raw) {
        return Json.parse(raw, Code.PROTOCOL);
    }

    private static void reject(JsonNode schema, String... examples) {
        for (var raw : examples) {
            assertEquals(Code.BAD_ARGUMENTS, assertThrows(Failure.class,
                    () -> validateForDispatch(raw, schema)).code());
        }
    }

    @Test
    void localReferencesAndSiblingAssertionsAreBothRequired() {
        var schema = schema("""
                {"$defs":{"x/y~z":{"type":"integer","exclusiveMinimum":0}},
                 "properties":{"qty":{"$ref":"#/$defs/x~1y~0z","exclusiveMaximum":3}},
                 "required":["qty"],"additionalProperties":false}
                """);
        checkDispatchSchema(schema);
        assertEquals(2, validateForDispatch("{\"qty\":2}", schema).get("qty").intValue());
        // 旧入口继续只处理基础约束。未显式启用时不改变既有工作流。
        validate("{\"qty\":\"two\"}", schema);
        reject(schema, "{}", "{\"qty\":\"two\"}", "{\"qty\":0}", "{\"qty\":3}",
                "{\"qty\":2,\"extra\":1}", "{\"qty\":1,\"qty\":2}", "[]", "{} {}");
    }

    @Test
    void exclusiveAlternativesAndNegationDoNotCoerceValues() {
        var schema = schema("""
                {"allOf":[{"required":["v"]},{"not":{"properties":{"v":{"const":0}}}}],
                 "properties":{"v":{"oneOf":[{"type":"integer"},{"const":5},
                     {"anyOf":[{"type":"string","minLength":2,"maxLength":2},{"type":"null"}]}]}}}
                """);
        for (String value : new String[]{"-1", "null", "\"甲🙂\""}) {
            validateForDispatch("{\"v\":" + value + "}", schema);
        }
        reject(schema, "{}", "{\"v\":0}", "{\"v\":5}", "{\"v\":\"1\"}", "{\"v\":true}");
    }

    @Test
    void namedAndPatternPropertiesAreCumulativeAndExtraPropertiesAreChecked() {
        var schema = schema("""
                {"minProperties":1,"maxProperties":2,"properties":{"x1":{"type":"integer"}},
                 "patternProperties":{"^x[0-9]+$":{"minimum":2},"^x":{"type":"number"}},
                 "additionalProperties":{"type":"boolean"}}
                """);
        validateForDispatch("{\"x1\":2,\"flag\":false}", schema);
        reject(schema, "{}", "{\"x1\":1}", "{\"x1\":3.1}", "{\"x2\":1}", "{\"x2\":\"2\"}",
                "{\"flag\":\"true\"}", "{\"x1\":2,\"x2\":2,\"flag\":false}");
    }

    @Test
    void numericEqualityAlsoAppliesToObjectsAndTuples() {
        var schema = schema("""
                {"properties":{"a":{"type":"array","minItems":2,"maxItems":3,
                 "prefixItems":[{"enum":[{"v":[1]}]}],"items":{"type":"object"},"uniqueItems":true}}}
                """);
        validateForDispatch("{\"a\":[{\"v\":[1.0]},{\"v\":[true]}]}", schema);
        reject(schema, "{\"a\":[{\"v\":[1]},{\"v\":[1.0]}]}", "{\"a\":[{\"v\":[1]},2]}",
                "{\"a\":[{\"v\":[1]}]}", "{\"a\":[{\"v\":[2]},{}]}");
    }

    @Test
    void anOptionalTreeAndAFiniteAlternativeCanTerminate() {
        var tree = schema("""
                {"type":"object","properties":{"v":{"type":"string"},"next":{"$ref":"#"}},"required":["v"]}
                """);
        validateForDispatch("{\"v\":\"a\",\"next\":{\"v\":\"b\"}}", tree);
        reject(tree, "{\"v\":\"a\",\"next\":{}}");
        var list = schema("""
                {"$defs":{"node":{"anyOf":[{"type":"null"},{"type":"object","required":["tail"],
                 "properties":{"tail":{"$ref":"#/$defs/node"}}}]}},"properties":{"head":{"$ref":"#/$defs/node"}}}
                """);
        validateForDispatch("{\"head\":{\"tail\":null}}", list);
        reject(list, "{\"head\":{\"tail\":true}}");
        validateForDispatch("{\"tail\":null}", schema("""
                {"type":["object","null"],"required":["tail"],"properties":{"tail":{"$ref":"#"}}}
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "null", "[]", "{\"type\":\"typo\"}", "{\"required\":[\"x\",\"x\"]}", "{\"enum\":[]}",
            "{\"$ref\":\"file:///unavailable\"}", "{\"$ref\":\"https://example.invalid/schema\"}",
            "{\"$ref\":\"#/missing\"}", "{\"$ref\":\"#/default\",\"default\":{}}",
            "{\"anyOf\":[true,{\"multipleOf\":0}]}", "{\"pattern\":\"(?<=a+)b\"}", "{\"pattern\":\"(a+)+\"}",
            "{\"$ref\":\"#\"}", "{\"anyOf\":[true,{\"$ref\":\"#\"}]}", "{\"not\":{\"$ref\":\"#\"}}",
            "{\"properties\":{\"next\":{\"$ref\":\"#\"}},\"required\":[\"next\"]}",
            "{\"minItems\":1,\"prefixItems\":[{\"$ref\":\"#\"}]}",
            "{\"type\":\"array\",\"minItems\":1,\"items\":{\"$ref\":\"#\"}}"
    })
    void refuseUncheckableSchemasBeforeDispatch(String json) {
        var schema = schema(json);
        assertEquals(Code.UNSUPPORTED_SCHEMA, assertThrows(Failure.class, () -> checkDispatchSchema(schema)).code());
        assertEquals(Code.UNSUPPORTED_SCHEMA, assertThrows(Failure.class,
                () -> validateForDispatch("{}", schema)).code());
    }

    @Test
    void stringRestrictionsMustBeDeclaredByTheTool() {
        String residual = Json.obj().put("text", "\\u4e00").toString();
        var unconstrained = schema("""
                {"properties":{"text":{"type":"string"}}}
                """);
        assertEquals("\\u4e00", validateForDispatch(residual, unconstrained).get("text").textValue());
        var input = Json.obj();
        var properties = input.putObject("properties");
        properties.putObject("contact").put("pattern", "^[^@]+@[^@]+$");
        properties.putObject("path").put("pattern", "^/");
        // 示例工具只接收解码后的文字。代码类工具可以保留反斜杠。
        properties.putObject("text").putObject("not").putArray("anyOf")
                .add(Json.obj().put("pattern", "\\\\u[0-9A-Fa-f]{4}"))
                .add(Json.obj().put("pattern", "[\\x00-\\x08\\x0b\\x0c\\x0e-\\x1f]"));
        validateForDispatch(Json.obj().put("text", "一🙂\t\n").put("path", "/demo")
                .put("contact", "a@example.invalid").toString(), input);
        reject(input, residual, Json.obj().put("text", "bad\001data").toString(), "{\"path\":\"relative\"}",
                "{\"contact\":\"missing\"}", "{\"contact\":\"a@b@c\"}");
    }

    @Test
    void inspectionAndMatchingShareOneBudgetPerRequest() {
        var rules = schema("""
                {"properties":{"a":{"type":"array","items":true}}}
                """);
        // 定义预检 3 次，匹配根、字段和数组再用 3 次。每项遍历和检查各用 1 次。
        String prefix = "{\"a\":[" + "0,".repeat(32_764);
        validateForDispatch(prefix + "0]}", rules);
        assertEquals(Code.LIMIT, assertThrows(Failure.class,
                () -> validateForDispatch(prefix + "0,0]}", rules)).code());
        validateForDispatch("{\"a\":[0]}", rules);
    }

    @Test
    void patternsAreBoundedAndAnchored() {
        var schema = schema("""
                {"properties":{"time":{"pattern":"^(?:[01]\\\\d|2[0-3]):[0-5]\\\\d$"},
                               "note":{"pattern":"\\\\S"}}}
                """);
        validateForDispatch("{\"time\":\"23:59\",\"note\":\" 字\"}", schema);
        reject(schema, "{\"time\":\"25:00\"}", "{\"time\":\"15:00\\n\"}", "{\"note\":\"   \"}",
                "{\"note\":\" \"}");
        var expensive = schema("{\"properties\":{\"v\":{\"pattern\":\"^a*a*a*b$\"}}}");
        String input = "{\"v\":\"" + "a".repeat(200) + "\"}";
        assertEquals(Code.LIMIT, assertThrows(Failure.class, () -> validateForDispatch(input, expensive)).code());
        validateForDispatch("{\"v\":\"ab\"}", expensive);
    }
}
