package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static dev.toolcall.compat.ToolCallStream.*;

/** 扫描游标跨分片保留。普通路径不拼接历史重扫，只有可能匹配的短后缀会等待下一片。 */
final class ContentFilter {
    private enum Type { XML, NAME, EXAMPLE, ORPHAN }
    private static final class Prefix {
        final Map<Character, Prefix> next = new HashMap<>();
        Type type;
        void add(String word, Type token) {
            Prefix node = this;
            for (int i = 0; i < word.length(); i++)
                node = node.next.computeIfAbsent(word.charAt(i), k -> new Prefix());
            node.type = token;
        }
    }

    private static final Prefix TAGS = new Prefix();
    static {
        for (String tag : List.of("tool_call", "tool_calls", "qwen:tool_call", "function_calls")) {
            TAGS.add("<" + tag + ">", Type.XML);
            TAGS.add("</" + tag + ">", Type.ORPHAN);
        }
        TAGS.add("<function=", Type.XML);
        for (char ch : new char[]{' ', '\t', '\n', '\r'}) {
            TAGS.add("<invoke" + ch, Type.XML);
            TAGS.add("<example" + ch, Type.EXAMPLE);
        }
        TAGS.add("<example>", Type.EXAMPLE);
        for (String prefix : List.of("｜DSML｜", "｜｜DSML｜｜", "|DSML|", "||DSML||")) {
            TAGS.add("<" + prefix, Type.XML);
            TAGS.add("</" + prefix, Type.ORPHAN);
        }
        for (String tag : List.of("<previous_tool_call>", "</previous_tool_call>", "</function>",
                "</invoke>", "</parameter>", "<parameter=", "<parameter name="))
            TAGS.add(tag, Type.ORPHAN);
    }

    private final ToolCallStream stream;
    private final Consumer<String> sink;
    private final Prefix names = new Prefix();
    private final StringBuilder raw = new StringBuilder();
    private final StringBuilder clean = new StringBuilder();
    private final List<Candidate> candidates = new ArrayList<>();
    private final List<Span> hidden = new ArrayList<>();
    private record Span(int start, int end) {}
    private int pos, from, emitted, start;
    private int fenceLength;
    private char fenceChar;
    private boolean lineFence, example;
    private Capture capture;

    ContentFilter(ToolCallStream stream, Consumer<String> sink) {
        this.stream = stream;
        this.sink = sink;
        for (String tool : stream.tools) {
            names.add(tool + "{", Type.NAME);
            names.add(tool + "(", Type.NAME);
        }
    }

    void accept(String text) {
        raw.append(text);
        scan(false);
    }

    String finish() {
        scan(true);
        if (capture != null) throw fail(Code.PARTIAL_MARKUP);
        Json.checkUnicode(clean.toString());
        return text();
    }

    String text() { return clean.toString(); }
    List<Candidate> candidates() { return candidates; }

    String cleanRange(int begin, int end) {
        var out = new StringBuilder();
        int offset = begin;
        for (var span : hidden) {
            if (span.start >= end) break;
            if (span.end <= begin) continue;
            if (span.start > offset) out.append(raw, offset, span.start);
            offset = Math.min(end, span.end);
        }
        return out.append(raw, offset, end).toString();
    }

    private void flush() {
        clean.append(raw, from, pos);
        from = pos;
        int end = clean.length();
        // JSON 增量可能在一对 UTF-16 代理项之间断开。
        if (end > emitted && Character.isHighSurrogate(clean.charAt(end - 1))) end--;
        if (end > emitted) {
            String text = clean.substring(emitted, end);
            Json.checkUnicode(text);
            emitted = end;
            sink.accept(text);
        }
    }

    private void scan(boolean eof) {
        scanning: while (pos < raw.length()) {
            if (capture != null) {
                if (pos - start >= stream.limits.maxFragmentChars()) throw fail(Code.LIMIT);
                if (!capture.push(raw.charAt(pos++))) continue;
                List<Candidate> found = capture.found();
                if (found.isEmpty()) {
                    // 普通 JSON，完整保留原来的空格、顺序和精度。
                    clean.append(raw, start, pos);
                } else {
                    if (candidates.size() + found.size() > stream.limits.maxCalls()) throw fail(Code.LIMIT);
                    candidates.addAll(found);
                    hidden.add(new Span(start, pos));
                }
                capture = null;
                from = pos;
                continue;
            }
            char c = raw.charAt(pos);
            if (stream.tools.isEmpty()) { pos = raw.length(); break; }
            if (c == '`' || c == '~') {
                if (!codeRun(c, eof)) break;
                continue;
            }
            if (fenceLength > 0) { pos++; continue; }
            if (example) {
                if (c == '<' && closingExample(eof)) break;
                pos++;
                continue;
            }
            if (c == '{' || c == '[') {
                // JSON 只有以对象或对象数组开头才有成为完整调用的可能。
                int j = skipSpace(pos + 1);
                if (j == raw.length() && !eof) break;
                if (j < raw.length() && (c == '{' ? raw.charAt(j) == '"' : raw.charAt(j) == '{')) {
                    begin(new Capture.Bare(null, false, stream));
                    continue;
                }
            }
            boolean name = names.next.containsKey(c) && boundary(pos);
            if (c != '<' && !name) { pos++; continue; }
            Prefix node = c == '<' ? TAGS : names;
            int i = pos;
            while (i < raw.length() && node.type == null) {
                node = node.next.get(raw.charAt(i++));
                if (node == null) break;
            }
            if (node == null) { pos++; continue; } // 从下一个位置重试，保留重叠前缀
            if (node.type == null) {
                if (!eof) break;
                if (c == '<' && i - pos >= 3) throw fail(Code.PARTIAL_MARKUP);
                pos++;
                continue;
            }
            switch (node.type) {
                case ORPHAN -> throw fail(Code.PARTIAL_MARKUP);
                case EXAMPLE -> { example = true; pos = i; }
                case XML -> begin(new XmlCapture(stream));
                case NAME -> {
                    boolean parens = raw.charAt(i - 1) == '(';
                    if (parens) {
                        int next = skipSpace(i);
                        if (next == raw.length() && !eof) break scanning;
                        if (next == raw.length() || raw.charAt(next) != '{') { pos++; continue; }
                    }
                    begin(new Capture.Bare(raw.substring(pos, i - 1), parens, stream));
                    pos = parens ? i : i - 1;
                }
            }
        }
        if (capture == null) flush();
    }

    private void begin(Capture next) {
        flush();
        start = pos;
        capture = next;
    }

    private boolean boundary(int i) {
        if (i == 0) return true;
        char prev = raw.charAt(i - 1);
        return !Character.isLetterOrDigit(prev) && prev != '_' && prev != '-';
    }

    private int skipSpace(int i) {
        int begin = i;
        while (i < raw.length() && Character.isWhitespace(raw.charAt(i))) {
            if (i - begin >= 512) throw fail(Code.LIMIT);
            i++;
        }
        return i;
    }

    private boolean closingExample(boolean eof) {
        String close = "</example>";
        for (int j = 0; j < close.length(); j++) {
            if (pos + j == raw.length()) return !eof;
            if (raw.charAt(pos + j) != close.charAt(j)) return false;
        }
        example = false;
        pos += close.length() - 1;
        return false;
    }

    private boolean codeRun(char marker, boolean eof) {
        int end = pos + 1;
        while (end < raw.length() && raw.charAt(end) == marker) {
            if (end - pos >= 512) throw fail(Code.LIMIT);
            end++;
        }
        if (end == raw.length() && !eof) return false;
        int count = end - pos;
        int left = pos;
        while (left > 0 && pos - left < 3 && raw.charAt(left - 1) == ' ') left--;
        boolean lineStart = left == 0 || raw.charAt(left - 1) == '\n' || raw.charAt(left - 1) == '\r';
        if (fenceLength == 0) {
            lineFence = lineStart && count >= 3;
            if (lineFence || marker == '`') { fenceChar = marker; fenceLength = count; }
        } else if (fenceChar == marker) {
            if (!lineFence && count == fenceLength) fenceLength = 0;
            else if (lineFence && lineStart && count >= fenceLength) {
                int j = end;
                while (j < raw.length() && (raw.charAt(j) == ' ' || raw.charAt(j) == '\t')) j++;
                if (j == raw.length() && !eof) return false;
                if (j == raw.length() || raw.charAt(j) == '\r' || raw.charAt(j) == '\n') fenceLength = 0;
            }
        }
        pos = end;
        return true;
    }
}
