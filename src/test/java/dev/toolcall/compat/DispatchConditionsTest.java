package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static dev.toolcall.compat.ArgumentChecks.*;
import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.*;

class DispatchConditionsTest {
    private static JsonNode schema(String document) {
        return Json.parse(document, Code.PROTOCOL);
    }

    private static void reject(JsonNode schema, String... requests) {
        for (String request : requests) {
            assertEquals(Code.BAD_ARGUMENTS, assertThrows(Failure.class,
                    () -> validateForDispatch(request, schema)).code());
        }
    }

    @Test
    void multiplesUseDecimalValuesWithoutRounding() {
        var rules = schema("""
                {"properties":{"v":{"multipleOf":0.01},"qty":{"multipleOf":5}}}
                """);
        checkDispatchSchema(rules);
        for (var value : new String[]{"0", "-0.29", "1.2700", "10000000000000001.01", "9e-2"}) {
            validateForDispatch("{\"v\":" + value + ",\"qty\":-10}", rules);
        }
        // 数值规则只适用于数值，类型限制另行指定。
        validateForDispatch("{\"v\":\"0.001\"}", rules);
        reject(rules, "{\"v\":0.001}", "{\"v\":-0.299}", "{\"qty\":6}", "{\"v\":0.30000000000000001}");
        validate("{\"v\":0.001}", rules);
    }

    @Test
    void extremeExponentsCannotForceUnboundedDecimalExpansionOrSelectElse() {
        var rules = schema("""
                {"if":{"properties":{"v":{"multipleOf":0.1}}},"then":false,"else":true}
                """);
        for (String exponent : new String[]{"1e999999", "1e-999999"}) {
            var failure = assertThrows(Failure.class, () -> validateForDispatch("{\"v\":" + exponent + "}", rules));
            assertEquals(Code.LIMIT, failure.code());
        }
    }

    @Test
    void conditionalBranchesComposeWithLocalReferencesAndSiblingLimits() {
        var rules = schema("""
                {"$defs":{"refund":{"required":["action"],"properties":{"action":{"const":"refund"}}}},
                 "required":["amount"],"properties":{"amount":{"type":"number","minimum":0.01}},
                 "if":{"$ref":"#/$defs/refund"},
                 "then":{"required":["ticket"],"properties":{"amount":{"multipleOf":0.01}}},
                 "else":{"properties":{"amount":{"type":"integer"}}}}
                """);
        validateForDispatch("{\"action\":\"refund\",\"ticket\":\"A\",\"amount\":1.25}", rules);
        validateForDispatch("{\"action\":\"create\",\"amount\":2}", rules);
        reject(rules, "{\"action\":\"refund\",\"amount\":1}", "{\"action\":\"refund\",\"ticket\":\"A\",\"amount\":1.234}",
                "{\"action\":\"refund\",\"ticket\":\"A\",\"amount\":0}", "{\"amount\":1.25}", "{\"ticket\":\"A\"}");
        // 旧入口不自动切换到增强检查。
        validate("{\"action\":\"refund\",\"amount\":1}", rules);
    }

    @Test
    void predicatesAreLocalAndMayRejectAnEntireBranch() {
        var rules = schema("""
                {"allOf":[{"if":true},{"then":false},{"else":false}],
                 "if":{"required":["force"]},"then":false}
                """);
        validateForDispatch("{}", rules);
        reject(rules, "{\"force\":false}");
        reject(schema("{\"if\":false,\"else\":false}"), "{}");
        validateForDispatch("{}", schema("{\"if\":false,\"then\":false}"));
    }

    @Test
    void dependenciesApplyToTheWholeObjectAndIncludeNullFields() {
        var rules = schema("""
                {"dependentRequired":{"approval":["owner","amount"],"owner":["id"]},
                 "dependentSchemas":{"approval":{"properties":{"amount":{"exclusiveMinimum":0}}},
                                     "locked":false}}
                """);
        validateForDispatch("{}", rules);
        validateForDispatch("{\"approval\":null,\"owner\":\"A\",\"id\":7,\"amount\":2}", rules);
        validateForDispatch("{\"amount\":-2}", rules);
        reject(rules, "{\"approval\":null}", "{\"owner\":\"A\"}", "{\"approval\":1,\"owner\":\"A\",\"id\":7,\"amount\":0}",
                "{\"locked\":false}");
    }

    @Test
    void propertyNamesAndArrayMembershipUseTheDeclaredBounds() {
        var rules = schema("""
                {"propertyNames":{"pattern":"^[a-z]+$"},
                 "properties":{"events":{"contains":{"required":["ticket"],"type":"object"},
                                           "minContains":1,"maxContains":2},
                               "tags":{"contains":{"const":"blocked"},"minContains":0,"maxContains":0}}}
                """);
        validateForDispatch("{\"events\":[0,{\"ticket\":\"A\"},{\"ticket\":\"B\"}],\"tags\":[\"ok\"]}", rules);
        reject(rules, "{\"WorkId\":1}", "{\"events\":[]}", "{\"events\":[null,4,{}]}",
                "{\"events\":[{\"ticket\":1},{\"ticket\":2},{\"ticket\":3}]}", "{\"tags\":[\"blocked\"]}");
        reject(schema("{\"properties\":{\"v\":{\"contains\":true}}}"), "{\"v\":[]}");
        validateForDispatch("{\"v\":[]}", schema("{\"properties\":{\"v\":{\"minContains\":3}}}"));
    }

    @Test
    void fixedLeadingLookbehindChecksAnAdjacentLiteral() {
        var rules = schema("""
                {"properties":{"fact":{"pattern":"(?<=a)b"},"ticket":{"pattern":"(?<=id-)123"}}}
                """);
        validateForDispatch("{\"fact\":\"前🙂ab后\",\"ticket\":\"prefix id-1234\"}", rules);
        reject(rules, "{\"fact\":\"ba\"}", "{\"fact\":\"a\"}", "{\"fact\":\"b\"}", "{\"fact\":\"a b\"}",
                "{\"ticket\":\"123\"}", "{\"ticket\":\"id-\"}", "{\"ticket\":\"id-🙂123\"}");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"multipleOf\":0}", "{\"multipleOf\":-1}", "{\"multipleOf\":\"0.1\"}", "{\"multipleOf\":1e-999999}",
            "{\"if\":0}", "{\"if\":false,\"then\":{\"$ref\":\"https://example.invalid/x\"}}",
            "{\"if\":true,\"else\":{\"unknownKeyword\":0}}", "{\"if\":{\"$ref\":\"#\"}}",
            "{\"if\":true,\"then\":{\"$ref\":\"#\"}}", "{\"if\":false,\"else\":{\"$ref\":\"#\"}}",
            "{\"dependentRequired\":{\"a\":[\"b\",\"b\"]}}", "{\"dependentRequired\":{\"a\":\"b\"}}",
            "{\"dependentRequired\":true}", "{\"dependentSchemas\":{\"x\":{\"$ref\":\"#\"}}}",
            "{\"dependentSchemas\":[]}", "{\"contains\":1}", "{\"minContains\":-1}", "{\"maxContains\":1.5}",
            "{\"propertyNames\":[]}", "{\"type\":\"array\",\"contains\":{\"$ref\":\"#\"}}",
            "{\"pattern\":\"(?<=a.)b\"}", "{\"pattern\":\"(?<=a|b)c\"}", "{\"pattern\":\"(?<!a)b\"}",
            "{\"pattern\":\"(?<=a)^b\"}", "{\"pattern\":\"(?<=a)+\"}", "{\"pattern\":\"(?<=)x\"}",
            "{\"pattern\":\"(?<=a)b|c\"}", "{\"pattern\":\"(?<=a)b?\"}", "{\"pattern\":\"(?<=a)\"}",
            "{\"pattern\":\"(?<=中)b\"}", "{\"pattern\":\"(?<=a)文\"}", "{\"pattern\":\"(?<=a)b$\"}",
            "{\"pattern\":\"(?<=abcdefghijklmnopqrstuvwxyz0123456)x\"}",
            "{\"pattern\":\"(?<=x)abcdefghijklmnopqrstuvwxyz0123456\"}"
    })
    void preflightChecksEvenUnselectedBranches(String document) {
        var rules = schema(document);
        assertEquals(Code.UNSUPPORTED_SCHEMA, assertThrows(Failure.class, () -> checkDispatchSchema(rules)).code());
        assertEquals(Code.UNSUPPORTED_SCHEMA, assertThrows(Failure.class, () -> validateForDispatch("{}", rules)).code());
    }
}
