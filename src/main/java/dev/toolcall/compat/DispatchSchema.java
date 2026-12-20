package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;

import static dev.toolcall.compat.ToolCallStream.*;

/**
 * 仅供主动启用的派发校验。先检查所有分支，再匹配参数，避免遇到未知断言仍然放行。
 * 不执行通用 Schema 加载或远程解析。每次调用使用独立的引用表和工作量上限。
 */
final class DispatchSchema {
    private static final Set<String> TYPES = Set.of("object", "array", "string", "integer", "number", "boolean", "null");
    private static final List<String> GROUPS = List.of("allOf", "anyOf", "oneOf");
    private final Map<String, JsonNode> schemas = new HashMap<>();
    private final Map<String, Pattern> patterns = new HashMap<>();
    private final Set<String> references = new HashSet<>();
    private int remaining = 65_536;

    DispatchSchema(JsonNode root) {
        if (root == null) throw fail(Code.UNSUPPORTED_SCHEMA);
        inspect(root, "#", 0);
        require(schemas.keySet().containsAll(references));
        if (!references.isEmpty()) {
            // 同一参数值上绕回原 Schema 会让分支顺序改变结论。进入属性或数组元素后才允许递归。
            Set<JsonNode> done = Collections.newSetFromMap(new IdentityHashMap<>());
            for (String ref : references) checkCycles(schemas.get(ref), new HashSet<>(), done, 0);
            // 从可选的工具入参出发，不能用一个不可终止的备选分支否掉整个 anyOf。
            require(canTerminate(root, new HashSet<>(), 0));
            for (var input : root.path("properties")) require(canTerminate(input, new HashSet<>(), 0));
        }
    }

    void validate(JsonNode value) {
        check(value, schemas.get("#"), 0);
    }

    private void charge(int cost) {
        if (cost > remaining) throw fail(Code.LIMIT);
        remaining -= cost;
    }

    private void visit(int depth) {
        if (depth > Json.MAX_DEPTH) throw fail(Code.LIMIT);
        charge(1);
    }

    private static void require(boolean valid) {
        if (!valid) throw fail(Code.UNSUPPORTED_SCHEMA);
    }

    private void checkCycles(JsonNode schema, Set<String> path, Set<JsonNode> done, int depth) {
        if (done.contains(schema)) return;
        visit(depth);
        if (schema.has("$ref")) {
            String ref = schema.get("$ref").textValue();
            require(path.add(ref));
            checkCycles(schemas.get(ref), path, done, depth + 1);
            path.remove(ref);
        }
        for (String group : GROUPS) {
            for (var branch : schema.path(group)) checkCycles(branch, path, done, depth + 1);
        }
        for (String key : List.of("not", "if", "then", "else")) {
            if (schema.has(key)) checkCycles(schema.get(key), path, done, depth + 1);
        }
        for (var dependent : schema.path("dependentSchemas")) checkCycles(dependent, path, done, depth + 1);
        done.add(schema);
    }

    private void strings(JsonNode array, boolean type) {
        require(array.isArray() && (!type || !array.isEmpty()));
        charge(array.size());
        Set<String> seen = new HashSet<>();
        for (var name : array) {
            require(name.isTextual() && seen.add(name.textValue()) && (!type || TYPES.contains(name.textValue())));
        }
    }

    // 仅登记实际 Schema 位置。指向示例、默认值或普通属性值的指针不参与解析。
    private void inspect(JsonNode schema, String path, int depth) {
        visit(depth);
        if (path.length() > 8192 || schemas.size() >= 4096) throw fail(Code.LIMIT);
        schemas.put(path, schema);
        if (schema.isBoolean()) return;
        require(schema.isObject());
        for (var field : schema.properties()) {
            String key = field.getKey();
            JsonNode val = field.getValue();
            switch (key) {
                case "title", "description", "default", "examples", "example", "format",
                     "readOnly", "writeOnly", "deprecated", "$comment" -> { /* 仅注释 */ }
                case "$id" -> require(depth == 0 && val.isTextual());
                case "$schema" -> require(depth == 0 &&
                        "https://json-schema.org/draft/2020-12/schema".equals(val.asText()));
                case "$ref" -> {
                    String ref = val.asText();
                    require(ref.equals("#") || ref.startsWith("#/") && !ref.contains("%"));
                    references.add(ref);
                }
                case "type" -> {
                    if (val.isTextual()) require(TYPES.contains(val.textValue()));
                    else strings(val, true);
                }
                case "required" -> strings(val, false);
                case "dependentRequired" -> {
                    require(val.isObject());
                    charge(val.size());
                    for (var names : val) strings(names, false);
                }
                case "const" -> { /* 任意 JSON 值 */ }
                case "enum" -> require(val.isArray() && !val.isEmpty());
                case "minLength", "maxLength", "minItems", "maxItems", "minContains", "maxContains",
                     "minProperties", "maxProperties" ->
                        require(val.isIntegralNumber() && val.canConvertToLong() && val.longValue() >= 0);
                case "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum", "multipleOf" -> {
                    require(val.isNumber() && (!(val.isDouble() || val.isFloat()) || Double.isFinite(val.doubleValue())));
                    if (key.equals("multipleOf")) require(val.decimalValue().signum() > 0 && boundedDecimal(val.decimalValue()));
                }
                case "uniqueItems" -> require(val.isBoolean());
                case "pattern" -> {
                    require(val.isTextual());
                    patterns.computeIfAbsent(val.textValue(), DispatchSchema::simplePattern);
                }
                case "properties", "patternProperties", "dependentSchemas", "$defs", "definitions" -> {
                    require(val.isObject());
                    for (var entry : val.properties()) {
                        if (key.equals("patternProperties")) {
                            patterns.computeIfAbsent(entry.getKey(), DispatchSchema::simplePattern);
                        }
                        String part = entry.getKey().replace("~", "~0").replace("/", "~1");
                        inspect(entry.getValue(), path + "/" + key + "/" + part, depth + 1);
                    }
                }
                case "additionalProperties", "items", "contains", "propertyNames", "not", "if", "then", "else" ->
                        inspect(val, path + "/" + key, depth + 1);
                case "anyOf", "allOf", "oneOf", "prefixItems" -> {
                    require(val.isArray() && !val.isEmpty());
                    for (int i = 0; i < val.size(); i++) inspect(val.get(i), path + "/" + key + "/" + i, depth + 1);
                }
                default -> throw fail(Code.UNSUPPORTED_SCHEMA);
            }
        }
    }

    // 仅接受字面字符、基础字符类、简单重复和一层可选或选择分组。
    // 不将未审查的任意表达式直接交给正则引擎。
    private static final String CHAR_CLASS = "\\[\\^?(?:[a-zA-Z0-9_@.-]|\\\\x[0-9A-Fa-f]{2}){1,32}\\]";
    private static final String ATOM = "(?:[a-zA-Z0-9_:@/ .-]|\\\\[dDwWsS.\\\\-]|" + CHAR_CLASS + ")"
            + "(?:[+*?]|\\{[1-9][0-9]?\\})?";
    private static final String SEQUENCE = "(?:" + ATOM + ")++";
    private static final Pattern SIMPLE = Pattern.compile("(?:"
            + ATOM + "|\\((?:\\?:)?" + SEQUENCE + "(?:\\|" + SEQUENCE + ")*+\\)\\??)++");
    private static final Pattern LITERAL = Pattern.compile("[a-zA-Z0-9_:@/ -]{1,32}");

    private static Pattern simplePattern(String pattern) {
        require(!pattern.isEmpty() && pattern.length() <= 128);
        // 此处只查询是否存在匹配，无需返回命中位置。两段都是非空短字面串时，
        // (?<=前缀)后缀 等价于查找相邻的两段；任何一侧携带正则元字符均拒绝。
        if (pattern.startsWith("(?<=")) {
            int end = pattern.indexOf(')', 4);
            require(end >= 0);
            String prefix = pattern.substring(4, end);
            String suffix = pattern.substring(end + 1);
            require(LITERAL.matcher(prefix).matches() && LITERAL.matcher(suffix).matches());
            return Pattern.compile(prefix + suffix, Pattern.LITERAL);
        }
        // 空串上的多重可选分支可能不读取字符，另行限制分支数量。
        require(pattern.chars().filter(c -> "?*+|".indexOf(c) >= 0).count() <= 8);
        int start = pattern.startsWith("^") ? 1 : 0;
        int end = pattern.endsWith("$") ? pattern.length() - 1 : pattern.length();
        require(end > start && SIMPLE.matcher(pattern.substring(start, end)).matches());
        try {
            // 使用 ECMAScript 空白集合。Java 默认的 \s 不含不换行空格等 Unicode 空白。
            String space = "\\t-\\r \\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff";
            var body = new StringBuilder();
            for (int i = 0; i < end; i++) {
                char c = pattern.charAt(i);
                if (c != '\\') {
                    body.append(c);
                    continue;
                }
                // 一次读取一个转义，避免误改字面上的反斜杠及其后的 s。
                char next = pattern.charAt(++i);
                if (next == 's' || next == 'S') body.append(next == 's' ? "[" : "[^").append(space).append(']');
                else body.append(c).append(next);
            }
            if (end < pattern.length()) body.append("\\z");
            return Pattern.compile(body.toString());
        } catch (IllegalArgumentException invalid) {
            throw fail(Code.UNSUPPORTED_SCHEMA);
        }
    }

    private boolean contains(String pattern, String input) {
        // 匹配与其他分支共享每次验证的预算，包括回溯时重复的字符访问。
        return patterns.get(pattern).matcher(new CharSequence() {
            public int length() { return input.length(); }
            public char charAt(int index) { charge(1); return input.charAt(index); }
            public CharSequence subSequence(int start, int end) { return input.subSequence(start, end); }
        }).find();
    }

    // 避免必填对象或非空数组把局部引用连成永远无法结束的链。可选递归由运行时深度限制保护。
    private boolean canTerminate(JsonNode s, Set<String> path, int depth) {
        visit(depth);
        if (s.has("$ref")) {
            String ref = s.get("$ref").asText();
            if (!path.add(ref)) return false;
            boolean finite = schemas.containsKey(ref) && canTerminate(schemas.get(ref), path, depth + 1);
            path.remove(ref);
            if (!finite) return false;
        }
        var type = s.path("type");
        if (!type.isArray() || type.size() == 1) {
            for (var key : s.path("required")) {
                var child = s.path("properties").get(key.asText());
                if (child != null && !canTerminate(child, path, depth + 1)) return false;
            }
            long min = s.path("minItems").asLong();
            var prefix = s.path("prefixItems");
            for (int i = 0; i < Math.min(min, prefix.size()); i++) {
                if (!canTerminate(prefix.get(i), path, depth + 1)) return false;
            }
            if (s.has("items") && min > prefix.size()
                    && !canTerminate(s.get("items"), path, depth + 1)) return false;
            if (s.has("contains") && s.path("minContains").asLong(1) > 0
                    && !canTerminate(s.get("contains"), path, depth + 1)) return false;
        }
        for (var child : s.path("allOf")) if (!canTerminate(child, path, depth + 1)) return false;
        for (String name : List.of("anyOf", "oneOf")) {
            if (s.has(name) && s.path(name).valueStream().noneMatch(child -> canTerminate(child, path, depth + 1))) return false;
        }
        return true;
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
        visit(depth);
        if (schema.isBoolean()) {
            if (!schema.booleanValue()) throw fail(Code.BAD_ARGUMENTS);
            return;
        }
        charge(schema.path("required").size() + schema.path("enum").size());
        ValueConstraints.checkLocal(value, schema, true);
        if (schema.has("$ref")) check(value, schemas.get(schema.get("$ref").asText()), depth + 1);
        for (var name : GROUPS) {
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
        if (value.isObject()) {
            ValueConstraints.checkSize(value.size(), schema, "minProperties", "maxProperties");
            for (var entry : value.properties()) {
                charge(1);
                String name = entry.getKey();
                if (schema.has("propertyNames")) check(TextNode.valueOf(name), schema.get("propertyNames"), depth + 1);
                var required = schema.path("dependentRequired").path(name);
                charge(required.size());
                for (var field : required) if (!value.has(field.textValue())) throw fail(Code.BAD_ARGUMENTS);
                JsonNode dependent = schema.path("dependentSchemas").get(name);
                if (dependent != null) check(value, dependent, depth + 1);
                JsonNode child = schema.path("properties").get(name);
                boolean matched = child != null;
                if (child != null) check(entry.getValue(), child, depth + 1);
                for (var rule : schema.path("patternProperties").properties()) {
                    charge(1);
                    if (!contains(rule.getKey(), name)) continue;
                    matched = true;
                    check(entry.getValue(), rule.getValue(), depth + 1);
                }
                if (!matched && schema.has("additionalProperties"))
                    check(entry.getValue(), schema.get("additionalProperties"), depth + 1);
            }
        } else if (value.isArray()) {
            checkItems(value, schema, depth);
        } else if (value.isTextual() && schema.has("pattern")) {
            if (!contains(schema.get("pattern").asText(), value.textValue())) throw fail(Code.BAD_ARGUMENTS);
        } else if (value.isNumber()) {
            if (schema.has("multipleOf")) checkMultiple(value.decimalValue(), schema.get("multipleOf").decimalValue());
            if (schema.has("exclusiveMinimum") && value.decimalValue().compareTo(schema.get("exclusiveMinimum").decimalValue()) <= 0
                    || schema.has("exclusiveMaximum") && value.decimalValue().compareTo(schema.get("exclusiveMaximum").decimalValue()) >= 0)
                throw fail(Code.BAD_ARGUMENTS);
        }
    }

    // 很短的指数写法也能让求余运算分配巨大的整数。先限制精度和小数位，再按对齐后的位数扣减预算。
    private static boolean boundedDecimal(BigDecimal number) {
        return number.precision() <= 512 && Math.abs((long) number.scale()) <= 4096;
    }

    private void checkMultiple(BigDecimal number, BigDecimal step) {
        if (!boundedDecimal(number)) throw fail(Code.LIMIT);
        charge(number.precision() + step.precision() + Math.abs(number.scale() - step.scale()));
        if (number.remainder(step).signum() != 0) throw fail(Code.BAD_ARGUMENTS);
    }

    private void checkItems(JsonNode value, JsonNode schema, int depth) {
        boolean unique = schema.path("uniqueItems").asBoolean(false);
        JsonNode contains = schema.get("contains");
        int count = 0;
        for (int i = 0; i < value.size(); i++) {
            charge(1);
            JsonNode child = schema.path("prefixItems").get(i);
            if (child == null) child = schema.get("items");
            if (child != null) check(value.get(i), child, depth + 1);
            if (contains != null && matches(value.get(i), contains, depth + 1)) count++;
            if (unique) {
                charge(i);
                for (int j = 0; j < i; j++) {
                    if (ValueConstraints.equal(value.get(i), value.get(j), true)) throw fail(Code.BAD_ARGUMENTS);
                }
            }
        }
        if (contains != null && (count < schema.path("minContains").asLong(1)
                || count > schema.path("maxContains").asLong(Long.MAX_VALUE))) throw fail(Code.BAD_ARGUMENTS);
    }
}
