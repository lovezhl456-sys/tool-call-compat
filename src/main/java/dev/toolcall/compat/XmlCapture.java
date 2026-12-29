package dev.toolcall.compat;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static dev.toolcall.compat.ToolCallStream.*;
import static dev.toolcall.compat.ToolCallStream.Failure.fail;

/**
 * 仅处理已知标签，不解析 DTD、外部实体或表达式。
 * 读取参数值时只识别参数自己的结束标签。包装中的 JSON 有独立的引号和括号状态。
 */
final class XmlCapture implements Capture {
    private static final int MAX_TAG_CHARS = 512;
    private static final String SEED = "seed:tool_call";
    private static final Set<String> WRAPPERS = Set.of(
            "tool_call", "tool_calls", "qwen:tool_call", "calls", "function_calls", SEED);
    private static final String NAME = "(?<name>[A-Za-z0-9_.:-]{1,128})";
    private static final String QUOTED_NAME = "\\s+name\\s*=\\s*(['\"])" + NAME + "\\1";
    private static final Pattern FUNCTION = Pattern.compile("function=" + NAME);
    private static final Pattern NAMED_FUNCTION = Pattern.compile("function" + QUOTED_NAME);
    private static final Pattern INVOKE = Pattern.compile("invoke" + QUOTED_NAME);
    private static final Pattern PARAMETER = Pattern.compile("parameter=" + NAME);
    private static final Pattern NAMED_PARAMETER = Pattern.compile("parameter" + QUOTED_NAME
            + "(?:\\s+string\\s*=\\s*(?<quote>['\"])(?<string>true|false)\\k<quote>)?");
    private static final String DSML_PREFIX = "(?:｜DSML｜|｜｜DSML｜｜|\\|DSML\\||\\|\\|DSML\\|\\|)\\s*";
    private static final Pattern DSML = Pattern.compile("^" + DSML_PREFIX);
    private static final Pattern NESTED_PARAMETER = Pattern.compile("<(?:" + DSML_PREFIX + ")?(?:"
            + NAMED_PARAMETER.pattern() + "|parameter=[a-zA-Z0-9_.:-]{1,128})>");

    private final CallContext context;
    private final List<Candidate> calls = new ArrayList<>();
    private final StringBuilder tag = new StringBuilder();
    private final StringBuilder value = new StringBuilder();

    // 由外向内分别为可选包装、函数、参数。每个层级只接受与开头匹配的结束标签。
    private String prefix;
    private String wrapperEnd;
    private boolean seed;
    private String callEnd;
    private String function;
    private String format;
    private ObjectNode arguments;
    private String parameterEnd;
    private String parameter;
    private String stringFlag;
    private Balance json;

    XmlCapture(CallContext context) {
        this.context = context;
    }

    @Override
    public List<Candidate> found() {
        return calls;
    }

    @Override
    public boolean push(char c) {
        if (parameterEnd != null) {
            readParameter(c);
            return false;
        }
        if (json != null) {
            readJson(c);
            return false;
        }
        if (tag.isEmpty()) {
            if (Character.isWhitespace(c)) return false;
            if (canStartJson(c)) {
                json = new Balance();
                readJson(c);
                return false;
            }
            if (c != '<') throw fail(Code.PARTIAL_MARKUP);
        }
        if (tag.length() > MAX_TAG_CHARS) throw fail(Code.LIMIT);
        if (c != '>') {
            tag.append(c);
            return false;
        }
        String token = tag.substring(1).stripTrailing();
        tag.setLength(0);
        return consumeTag(token);
    }

    private boolean canStartJson(char c) {
        return !seed && (c == '{' || c == '[') && wrapperEnd != null && function == null && calls.isEmpty();
    }

    private void readJson(char c) {
        value.append(c);
        if (!json.push(c)) return;
        calls.addAll(Capture.decode(value.toString(), true, context));
        json = null;
        value.setLength(0);
    }

    private void readParameter(char c) {
        value.append(c);
        if (c != '>') return;
        int end = value.length() - parameterEnd.length();
        if (end < 0 || !value.substring(end).equals(parameterEnd)) return;
        putParameter(value.substring(0, end));
        value.setLength(0);
        parameterEnd = null;
    }

    private boolean consumeTag(String token) {
        if (token.equals(wrapperEnd)) {
            if (function != null || calls.isEmpty()) throw fail(Code.PARTIAL_MARKUP);
            return true;
        }
        if (token.equals(callEnd)) {
            if (calls.size() >= context.limits.maxCalls()) throw fail(Code.LIMIT);
            calls.add(new Candidate(format, function, arguments.toString()));
            function = null;
            callEnd = null;
            return wrapperEnd == null;
        }

        String body = stripMatchingPrefix(token);
        if (wrapperEnd == null && function == null && WRAPPERS.contains(body)) {
            seed = SEED.equals(body);
            if (seed && !prefix.isEmpty()) throw fail(Code.PARTIAL_MARKUP);
            wrapperEnd = "/" + token;
        } else if (function == null) {
            openFunction(body);
        } else {
            openParameter(body);
        }
        return false;
    }

    private String stripMatchingPrefix(String token) {
        var dsml = DSML.matcher(token);
        String current = dsml.find() ? dsml.group() : "";
        if (prefix == null) prefix = current;
        if (!prefix.equals(current)) throw fail(Code.PARTIAL_MARKUP);
        return token.substring(current.length());
    }

    private void openFunction(String body) {
        var simple = FUNCTION.matcher(body);
        var invoke = INVOKE.matcher(body);
        if (seed) {
            // 每个 Seed 外层块只对应一个函数。托管模型的属性写法只在此块内识别。
            var named = NAMED_FUNCTION.matcher(body);
            if (!calls.isEmpty()) throw fail(Code.PARTIAL_MARKUP);
            if (simple.matches()) function = simple.group("name");
            else if (named.matches()) function = named.group("name");
            else throw fail(Code.PARTIAL_MARKUP);
            callEnd = "/function";
            format = "seed-xml";
        } else if (simple.matches()) {
            function = simple.group("name");
            callEnd = "/" + prefix + "function";
            format = "function-xml";
        } else if (invoke.matches()) {
            function = invoke.group("name");
            callEnd = "/" + prefix + "invoke";
            format = "invoke-xml";
        } else {
            throw fail(Code.PARTIAL_MARKUP);
        }
        if (!context.tools.contains(function)) throw fail(Code.UNLISTED_TOOL);
        if (!prefix.isEmpty()) format = "dsml";
        arguments = Json.obj();
    }

    private void openParameter(String body) {
        var simple = PARAMETER.matcher(body);
        var named = NAMED_PARAMETER.matcher(body);
        if (simple.matches()) {
            parameter = simple.group("name");
            stringFlag = null;
        } else if (named.matches()) {
            parameter = named.group("name");
            stringFlag = named.group("string");
        } else {
            throw fail(Code.PARTIAL_MARKUP);
        }
        if (arguments.has(parameter)) throw fail(Code.BAD_ARGUMENTS);
        parameterEnd = "</" + prefix + "parameter>";
    }

    private void putParameter(String raw) {
        // 参数缺失闭合符和字面示例在这里不可区分。原样保留候选并提示宿主，不猜测第二个参数。
        if (NESTED_PARAMETER.matcher(raw).find()) context.note(Notice.AMBIGUOUS_PARAMETER);
        // Seed 模板紧贴标签写入原值，换行、实体字面量和看似 JSON 的字符串都可能是业务数据。
        // 未声明类型时不猜测，也不执行 Python 表达式。具名参数显式声明 false 才按 JSON 解码。
        if (seed && stringFlag == null) {
            Json.checkUnicode(raw);
            arguments.put(parameter, raw);
            return;
        }
        String data = seed ? decodeEntities(raw) : decodeValue(raw);
        if ("false".equals(stringFlag)) {
            arguments.set(parameter, Json.parse(data, Code.BAD_ARGUMENTS));
            return;
        }
        // 未指定类型时只尝试解析容器。即使内容是 001 或 false，也保留原始字符串。
        String trimmed = data.strip();
        if (stringFlag == null && (trimmed.startsWith("{") || trimmed.startsWith("["))) {
            try {
                arguments.set(parameter, Json.parse(data, Code.BAD_ARGUMENTS));
                return;
            } catch (Failure ignored) {
                // 可能是以括号开头的普通文本。
            }
        }
        arguments.put(parameter, data);
    }

    private static String decodeValue(String raw) {
        // 只去掉协议分隔的首尾各一个换行。最后才解码 &amp;，防止多次展开。
        if (raw.startsWith("\r\n")) raw = raw.substring(2);
        else if (raw.startsWith("\n")) raw = raw.substring(1);
        if (raw.endsWith("\r\n")) raw = raw.substring(0, raw.length() - 2);
        else if (raw.endsWith("\n")) raw = raw.substring(0, raw.length() - 1);
        return decodeEntities(raw);
    }

    private static String decodeEntities(String raw) {
        String data = raw.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&apos;", "'").replace("&amp;", "&");
        Json.checkUnicode(data);
        return data;
    }
}
