package dev.toolcall.compat;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;

import static dev.toolcall.compat.ToolCallStream.*;

final class Json {
    private Json() {}

    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(96)
                    .maxNumberLength(512).maxNameLength(8192).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    static ObjectNode obj() { return JSON.createObjectNode(); }

    static JsonNode parse(String source, Code code) {
        try {
            JsonNode value = JSON.readTree(source);
            if (value == null || value.isMissingNode()) throw fail(code);
            return value;
        } catch (IOException | ArithmeticException e) {
            throw fail(code);
        }
    }

    static ObjectNode object(String source, Code code) {
        if (parse(source, code) instanceof ObjectNode result) return result;
        throw fail(code);
    }

    static ObjectNode arguments(String source) {
        ObjectNode args = object(source, Code.BAD_ARGUMENTS);
        checkStrings(args);
        return args;
    }

    private static void checkStrings(JsonNode value) {
        if (value.isTextual()) checkUnicode(value.asText());
        else if (value.isObject()) value.properties().forEach(entry -> {
            checkUnicode(entry.getKey());
            checkStrings(entry.getValue());
        });
        else if (value.isArray()) value.forEach(Json::checkStrings);
    }

    static void checkUnicode(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isSurrogate(c) && (!Character.isHighSurrogate(c) || ++i == s.length()
                    || !Character.isLowSurrogate(s.charAt(i)))) throw fail(Code.PROTOCOL);
        }
    }

    static String optional(JsonNode o, String field) {
        JsonNode v = o.get(field);
        if (v == null || v.isNull()) return null;
        if (!v.isTextual()) throw fail(Code.PROTOCOL);
        return v.textValue();
    }

    static String required(JsonNode o, String field) {
        String v = optional(o, field);
        if (v == null) throw fail(Code.PROTOCOL);
        return v;
    }

    static int index(JsonNode o, String field) {
        JsonNode n = o.path(field);
        if (!n.isIntegralNumber() || !n.canConvertToInt() || n.intValue() < 0) throw fail(Code.PROTOCOL);
        return n.intValue();
    }

    static String consistent(String old, String value) {
        if (value == null || value.isEmpty()) return old;
        if (old != null && !old.equals(value)) throw fail(Code.CONFLICT);
        return value;
    }
}
