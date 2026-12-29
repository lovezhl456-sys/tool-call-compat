package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.toolcall.compat.ToolCallStream.Code.BAD_ARGUMENTS;
import static dev.toolcall.compat.ToolCallStream.Failure.fail;

/**
 * 对已经过 Schema 校验的调用再核对业务输入。期望值由宿主从本轮已确认的来源读取。
 * 不从模型内容提取授权，不做字符串转数字、二次解码或自动修正。
 */
public final class DispatchChecks {
    private DispatchChecks() {}

    /** 对象内的非空字段路径，支持数组索引和 JSON Pointer 转义。 */
    public static boolean validPointer(String path) {
        if (path == null || path.length() > 256 || !path.startsWith("/") || path.endsWith("/")
                || path.contains("//") || path.codePoints().anyMatch(Character::isISOControl)) return false;
        for (int i = path.indexOf('~'); i >= 0; i = path.indexOf('~', i + 2)) {
            if (!path.startsWith("~0", i) && !path.startsWith("~1", i)) return false;
        }
        return true;
    }

    /** 请求模型之前即可检查来源值。缺值、空白、容器和非有限数都不能作为标量依据。 */
    public static void checkSources(Map<String, ? extends JsonNode> expected) {
        if (expected == null || expected.isEmpty() || expected.size() > 64) throw fail(BAD_ARGUMENTS);
        for (var entry : expected.entrySet()) {
            var value = entry.getValue();
            if (!validPointer(entry.getKey()) || !scalar(value)) throw fail(BAD_ARGUMENTS);
            Json.checkUnicode(entry.getKey());
            if (value.isTextual()) Json.checkUnicode(value.textValue());
        }
    }

    private static boolean scalar(JsonNode value) {
        if (value == null) return false;
        if (value.isTextual()) return !value.textValue().isBlank();
        if (value.isNumber()) return !(value.isDouble() || value.isFloat()) || Double.isFinite(value.doubleValue());
        return value.isBoolean();
    }

    /** 每个指针都必须存在且与来源相符。数字按十进制值比较，字符串按原文比较。 */
    public static void checkArguments(JsonNode arguments, Map<String, ? extends JsonNode> expected) {
        checkSources(expected);
        if (arguments == null || !arguments.isObject()) throw fail(BAD_ARGUMENTS);
        for (var entry : expected.entrySet()) {
            var actual = arguments.at(entry.getKey());
            var value = entry.getValue();
            if (!scalar(actual)) throw fail(BAD_ARGUMENTS);
            if (value.isNumber() && actual.isNumber()) {
                if (value.decimalValue().compareTo(actual.decimalValue()) != 0) throw fail(BAD_ARGUMENTS);
            } else if (!value.equals(actual)) throw fail(BAD_ARGUMENTS);
        }
    }

    /** 预检一批不重复的业务对象编号。仅接受文本和整数，文本 1 与数字 1 不等价。 */
    public static void checkObjectIds(JsonNode expectedIds) {
        identities(expectedIds);
    }

    private static Object identity(JsonNode id) {
        if (id != null && id.isIntegralNumber()) return id.bigIntegerValue();
        if (id != null && id.isTextual() && !id.textValue().isBlank()) {
            Json.checkUnicode(id.textValue());
            return id.textValue();
        }
        throw fail(BAD_ARGUMENTS);
    }

    private static Set<Object> identities(JsonNode ids) {
        if (ids == null || !ids.isArray() || ids.isEmpty() || ids.size() > 128) throw fail(BAD_ARGUMENTS);
        var result = new HashSet<>();
        for (var id : ids) if (!result.add(identity(id))) throw fail(BAD_ARGUMENTS);
        return result;
    }

    /** 整批一一对应，允许乱序。漏项、多项、重复、编号类型错误或替换任何一项都拒绝。 */
    public static void checkObjects(List<? extends JsonNode> arguments, String pointer, JsonNode expectedIds) {
        var remaining = identities(expectedIds);
        if (!validPointer(pointer) || arguments == null || arguments.size() != remaining.size()) throw fail(BAD_ARGUMENTS);
        Json.checkUnicode(pointer);
        for (var args : arguments) {
            if (args == null || !args.isObject() || !remaining.remove(identity(args.at(pointer)))) throw fail(BAD_ARGUMENTS);
        }
        if (!remaining.isEmpty()) throw fail(BAD_ARGUMENTS);
    }
}
