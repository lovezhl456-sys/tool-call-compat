package dev.toolcall.compat;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static dev.toolcall.compat.ToolCallStream.*;

/**
 * 仅处理受支持的标签语法，不使用通用 XML 解析器，不解析 DTD、外部实体或表达式。
 * 在参数值中只识别对应的参数结束标签；JSON 字符串里的结束标签不参与层级判断。
 */
final class XmlCapture implements Capture {
    private static final Set<String> WRAPPERS = Set.of("tool_call", "tool_calls", "qwen:tool_call",
            "calls", "function_calls");
    private static final String NAME = "([A-Za-z0-9_.:-]{1,128})";
    private static final Pattern FUNCTION = Pattern.compile("function=" + NAME);
    private static final Pattern INVOKE = Pattern.compile("invoke\\s+name\\s*=\\s*(['\"])" + NAME + "\\1");
    private static final Pattern PARAM = Pattern.compile("parameter=" + NAME);
    private static final Pattern NAMED = Pattern.compile(
            "parameter\\s+name\\s*=\\s*(['\"])" + NAME + "\\1(?:\\s+string\\s*=\\s*(['\"])(true|false)\\3)?");
    private static final Pattern DSML = Pattern.compile("^(?:｜DSML｜|｜｜DSML｜｜|\\|DSML\\||\\|\\|DSML\\|\\|)\\s*");

    private final ToolCallStream stream;
    private final List<Candidate> calls = new ArrayList<>();
    private final StringBuilder tag = new StringBuilder();
    private final StringBuilder value = new StringBuilder();
    private String wrapperEnd, callEnd, parameterEnd, parameter, function, stringFlag, format, prefix;
    private ObjectNode args;
    private Balance json;

    XmlCapture(ToolCallStream stream) { this.stream = stream; }

    @Override public List<Candidate> found() { return calls; }

    @Override public boolean push(char c) {
        if (parameterEnd != null) {
            value.append(c);
            if (c == '>' && value.length() >= parameterEnd.length()
                    && value.substring(value.length() - parameterEnd.length()).equals(parameterEnd)) {
                value.setLength(value.length() - parameterEnd.length());
                putParameter(value.toString());
                value.setLength(0);
                parameterEnd = null;
            }
            return false;
        }
        if (json != null) {
            value.append(c);
            if (json.push(c)) {
                calls.addAll(Capture.decode(value.toString(), true, stream));
                json = null;
                value.setLength(0);
            }
            return false;
        }
        if (tag.isEmpty()) {
            if (Character.isWhitespace(c)) return false;
            if ((c == '{' || c == '[') && wrapperEnd != null && function == null && calls.isEmpty()) {
                json = new Balance();
                return push(c);
            }
            if (c != '<') throw fail(Code.PARTIAL_MARKUP);
        }
        if (tag.length() > 512) throw fail(Code.LIMIT);
        if (c != '>') { tag.append(c); return false; }
        String token = tag.substring(1).stripTrailing();
        tag.setLength(0);
        return consume(token);
    }

    private boolean consume(String token) {
        if (token.equals(wrapperEnd)) {
            if (function != null || calls.isEmpty()) throw fail(Code.PARTIAL_MARKUP);
            return true;
        }
        if (token.equals(callEnd)) {
            if (calls.size() >= stream.limits.maxCalls()) throw fail(Code.LIMIT);
            calls.add(new Candidate(format, function, args.toString()));
            function = callEnd = null;
            return wrapperEnd == null;
        }
        Matcher dsml = DSML.matcher(token);
        String current = dsml.find() ? dsml.group() : "";
        if (prefix == null) prefix = current;
        if (!prefix.equals(current)) throw fail(Code.PARTIAL_MARKUP);
        String body = token.substring(current.length());
        if (wrapperEnd == null && function == null && WRAPPERS.contains(body)) {
            wrapperEnd = "/" + token;
            return false;
        }
        Matcher fn = FUNCTION.matcher(body), invoke = INVOKE.matcher(body);
        if (function == null && (fn.matches() || invoke.matches())) {
            boolean simple = fn.matches();
            function = simple ? fn.group(1) : invoke.group(2);
            if (!stream.tools.contains(function)) throw fail(Code.UNLISTED_TOOL);
            args = Json.obj();
            callEnd = "/" + prefix + (simple ? "function" : "invoke");
            format = !prefix.isEmpty() ? "dsml" : simple ? "function-xml" : "invoke-xml";
            return false;
        }
        Matcher plain = PARAM.matcher(body), named = NAMED.matcher(body);
        if (function != null && (plain.matches() || named.matches())) {
            boolean simple = plain.matches();
            parameter = simple ? plain.group(1) : named.group(2);
            stringFlag = simple ? null : named.group(4);
            if (args.has(parameter)) throw fail(Code.BAD_ARGUMENTS);
            parameterEnd = "</" + prefix + "parameter>";
            return false;
        }
        throw fail(Code.PARTIAL_MARKUP);
    }

    private void putParameter(String raw) {
        // 只去掉协议用于分隔的首尾各一个换行。保留代码缩进、前导零及有意义的空格。
        if (raw.startsWith("\r\n")) raw = raw.substring(2);
        else if (raw.startsWith("\n")) raw = raw.substring(1);
        if (raw.endsWith("\r\n")) raw = raw.substring(0, raw.length() - 2);
        else if (raw.endsWith("\n")) raw = raw.substring(0, raw.length() - 1);
        String data = raw.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&apos;", "'").replace("&amp;", "&");
        Json.checkUnicode(data);
        String trimmed = data.strip();
        if ("false".equals(stringFlag)) args.set(parameter, Json.parse(data, Code.BAD_ARGUMENTS));
        else if (stringFlag == null && (trimmed.startsWith("{") || trimmed.startsWith("["))) {
            try { args.set(parameter, Json.parse(data, Code.BAD_ARGUMENTS)); }
            catch (Failure ignored) { args.put(parameter, data); }
        } else args.put(parameter, data);
    }
}
