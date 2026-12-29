package dev.toolcall.compat;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;

import static dev.toolcall.compat.ToolCallStream.*;
import static dev.toolcall.compat.ToolCallStream.Failure.fail;

/** 统一限制输入结构，避免把带有响应片段的第三方解析异常交给调用者。 */
final class Json {
    static final int MAX_DEPTH = 96;
    private static final StreamReadConstraints LIMITS = StreamReadConstraints.builder()
            .maxNestingDepth(MAX_DEPTH)
            .maxNumberLength(512)
            .maxNameLength(8192)
            .build();
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(LIMITS).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private Json() {}

    static ObjectNode obj() { return JSON.createObjectNode(); }

    static JsonNode parse(String source, Code code) {
        try {
            JsonNode value = JSON.readTree(source);
            if (value == null || value.isMissingNode()) throw fail(code);
            return value;
        } catch (IOException | ArithmeticException ignored) {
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
        if (value.isTextual()) {
            checkUnicode(value.textValue());
        } else if (value.isObject()) {
            for (var entry : value.properties()) {
                checkUnicode(entry.getKey());
                checkStrings(entry.getValue());
            }
        } else if (value.isArray()) {
            value.forEach(Json::checkStrings);
        }
    }

    /** 已收齐的字符串必须由完整的 Unicode 字符组成，拒绝落单的 UTF-16 代理项。 */
    static void checkUnicode(String text) {
        for (int i = 0; i < text.length(); i++) {
            char first = text.charAt(i);
            if (!Character.isSurrogate(first)) continue;
            if (i + 1 >= text.length() || !Character.isSurrogatePair(first, text.charAt(i + 1))) {
                throw fail(Code.PROTOCOL);
            }
            i++;
        }
    }

    static String optional(JsonNode object, String field) {
        JsonNode value = object.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw fail(Code.PROTOCOL);
        return value.textValue();
    }

    static String required(JsonNode object, String field) {
        String value = optional(object, field);
        if (value == null) throw fail(Code.PROTOCOL);
        return value;
    }

    static int index(JsonNode object, String field) {
        JsonNode value = object.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0) {
            throw fail(Code.PROTOCOL);
        }
        return value.intValue();
    }

    /** 增量里的空值不能抹掉已有标识。两个不同的非空值代表冲突。 */
    static String consistent(String previous, String value) {
        if (value == null || value.isEmpty()) return previous;
        if (previous != null && !previous.equals(value)) throw fail(Code.CONFLICT);
        return value;
    }
}
