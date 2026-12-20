package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static dev.toolcall.compat.DispatchChecks.*;
import static dev.toolcall.compat.ToolCallStream.*;
import static org.junit.jupiter.api.Assertions.*;

class DispatchChecksTest {
    private static JsonNode json(String raw) { return Json.parse(raw, Code.PROTOCOL); }

    private static void reject(Runnable check) {
        var failure = assertThrows(Failure.class, check::run);
        assertEquals(Code.BAD_ARGUMENTS, failure.code());
        assertFalse(failure.toString().contains("private-value"));
    }

    @Test
    void bindsNestedEscapedFieldsWithoutCoercionOrRounding() {
        var expected = Map.of("/order/0/id", json("\"private-value\""), "/gross~1net", json("50.00"),
                "/a~0b", json("false"), "/long", json("9007199254740993"));
        var valid = json("""
                {"order":[{"id":"private-value"}],"gross/net":50,"a~b":false,"long":9007199254740993}
                """);
        checkSources(expected);
        checkArguments(valid, expected);
        for (var bad : List.of("500", "50.00000000000000001", "\"50\"", "null", "true", "[]", "{}"))
            reject(() -> checkArguments(json(valid.toString().replace(":50,", ":"+bad+",")), expected));
        reject(() -> checkArguments(json(valid.toString().replace("993", "992")), expected));
        reject(() -> checkArguments(json(valid.toString().replace("private-value", "private-value ")), expected));
        reject(() -> checkArguments(json("{}"), expected));
        reject(() -> checkArguments(json("[]"), expected));
    }

    @ParameterizedTest
    @ValueSource(strings={"", "/", "//id", "/id/", "id", "/id~", "/~2", "/a\nb"})
    void pathCannotSilentlyReferToAnotherField(String pointer) {
        assertFalse(validPointer(pointer));
        reject(() -> checkSources(Map.of(pointer, json("true"))));
    }

    @Test
    void failClosedOnAbsentOrInvalidSource() {
        reject(() -> checkSources(null));
        reject(() -> checkSources(Map.of()));
        for (var raw : List.of("null", "\" \"", "[]", "{}"))
            reject(() -> checkSources(Map.of("/key", json(raw))));
        reject(() -> checkSources(Map.of("/key", Json.obj().put("key", Double.NaN).get("key"))));
        assertFalse(validPointer("/" + "a".repeat(256)));
    }

    @Test
    void coversTheWholeSetExactlyOnceAcrossAReorderedBatch() {
        var expected = json("[\"001\",1,9007199254740993]");
        var a = json("{\"id\":\"001\"}");
        var b = json("{\"id\":1}");
        var c = json("{\"id\":9007199254740993}");
        checkObjectIds(expected);
        checkObjects(List.of(c,b,a), "/id", expected);
        for (var wrong : List.of(a, b, json("{}"), json("{\"id\":null}"), json("{\"id\":9007199254740992}"),
                json("{\"id\":\"9007199254740993\"}"))) {
            reject(() -> checkObjects(List.of(a,b,wrong), "/id", expected));
        }
        reject(() -> checkObjects(List.of(a,b), "/id", expected));
        reject(() -> checkObjects(List.of(a,b,c,c), "/id", expected));
        reject(() -> checkObjects(List.of(a,b,c), "id", expected));
    }

    @Test
    void neverInfersANewObjectSetFromAmbiguousSource() {
        for (var raw : List.of("null", "[]", "[1,1]", "[\"A\",\"A\"]", "[null]", "[true]", "[1.5]", "[\" \"]", "[{}]"))
            reject(() -> checkObjectIds(json(raw)));
        var many = Json.obj().putArray("ids");
        for (int i=0;i<129;i++) many.add(i);
        reject(() -> checkObjectIds(many));
    }
}
