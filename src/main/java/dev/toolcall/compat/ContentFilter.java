package dev.toolcall.compat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static dev.toolcall.compat.ToolCallStream.*;

/** 每片从上次停下的字符继续。能确定的正文立即交付，尚未判定的前缀留在原文中。 */
final class ContentFilter {
    private enum Type { XML, NAME, EXAMPLE, ORPHAN }
    private enum Step { ADVANCED, NEED_MORE }
    private record Span(int start, int end) {}

    private static final String EXAMPLE_END = "</example>";
    private static final int MAX_LOOKAHEAD = 512;
    private static final Prefix TAGS = buildTags();

    private static final class Prefix {
        final Map<Character, Prefix> next = new HashMap<>();
        Type type;

        void add(String word, Type type) {
            Prefix node = this;
            for (int i = 0; i < word.length(); i++) {
                node = node.next.computeIfAbsent(word.charAt(i), ignored -> new Prefix());
            }
            node.type = type;
        }
    }

    private static Prefix buildTags() {
        var tags = new Prefix();
        for (String tag : List.of("tool_call", "tool_calls", "qwen:tool_call", "function_calls")) {
            tags.add("<" + tag + ">", Type.XML);
            tags.add("</" + tag + ">", Type.ORPHAN);
        }
        tags.add("<function=", Type.XML);
        for (char separator : new char[]{' ', '\t', '\n', '\r'}) {
            tags.add("<invoke" + separator, Type.XML);
            tags.add("<example" + separator, Type.EXAMPLE);
        }
        tags.add("<example>", Type.EXAMPLE);
        for (String prefix : List.of("｜DSML｜", "｜｜DSML｜｜", "|DSML|", "||DSML||")) {
            tags.add("<" + prefix, Type.XML);
            tags.add("</" + prefix, Type.ORPHAN);
        }
        for (String tag : List.of("<previous_tool_call>", "</previous_tool_call>", "</function>",
                "</invoke>", "</parameter>", "<parameter=", "<parameter name=")) {
            tags.add(tag, Type.ORPHAN);
        }
        return tags;
    }

    private final ToolCallStream stream;
    private final Consumer<String> sink;
    private final Prefix names = new Prefix();
    private final StringBuilder raw = new StringBuilder();
    private final StringBuilder clean = new StringBuilder();
    private final List<Candidate> candidates = new ArrayList<>();
    private final List<Span> hidden = new ArrayList<>();

    // cursor、pendingStart 是 raw 的偏移。emitted 是 clean 的偏移，不能混用。
    private int cursor;
    private int pendingStart;
    private int emitted;
    private Capture capture;
    private boolean inExample;
    private int fenceLength;
    private char fenceChar;
    private boolean lineFence;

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
        String text = clean.toString();
        Json.checkUnicode(text);
        return text;
    }

    String text() { return clean.toString(); }
    List<Candidate> candidates() { return candidates; }

    /** Responses 在多个 block 之间拆开同一条工具指令时，按原始区间还原各段正文。 */
    String cleanRange(int begin, int end) {
        var out = new StringBuilder();
        int offset = begin;
        for (Span span : hidden) {
            if (span.start >= end) break;
            if (span.end <= begin) continue;
            if (span.start > offset) out.append(raw, offset, span.start);
            offset = Math.min(end, span.end);
        }
        return out.append(raw, offset, end).toString();
    }

    private void scan(boolean eof) {
        if (stream.tools.isEmpty()) cursor = raw.length();
        while (cursor < raw.length()) {
            if (capture != null) {
                consumeCapture();
            } else if (scanText(eof) == Step.NEED_MORE) {
                break;
            }
        }
        if (capture == null) flushText();
    }

    private Step scanText(boolean eof) {
        char c = raw.charAt(cursor);
        if (c == '`' || c == '~') return scanCodeDelimiter(c, eof);
        if (fenceLength > 0) return advance();
        if (inExample) return scanExample(eof);
        if (c == '{' || c == '[') return scanJsonStart(c, eof);
        if (c == '<') return scanPrefix(TAGS, eof);
        if (names.next.containsKey(c) && atWordBoundary()) return scanPrefix(names, eof);
        return advance();
    }

    private Step advance() {
        cursor++;
        return Step.ADVANCED;
    }

    private Step scanJsonStart(char opening, boolean eof) {
        int next = skipSpace(cursor + 1);
        if (next == raw.length()) return eof ? advance() : Step.NEED_MORE;
        // 裸 JSON 只检查非空对象和以对象开头的数组。
        char expected = opening == '{' ? '"' : '{';
        if (raw.charAt(next) != expected) return advance();
        beginCapture(new Capture.Bare(null, false, stream));
        return Step.ADVANCED;
    }

    private Step scanPrefix(Prefix root, boolean eof) {
        Prefix node = root;
        int end = cursor;
        while (end < raw.length() && node.type == null) {
            node = node.next.get(raw.charAt(end++));
            // 只放行一个起点。比如 <<to 的第二个小于号可能仍然是标签开头。
            if (node == null) return advance();
        }
        if (node.type == null) {
            if (!eof) return Step.NEED_MORE;
            if (root == TAGS && end - cursor >= 3) throw fail(Code.PARTIAL_MARKUP);
            return advance();
        }
        switch (node.type) {
            case ORPHAN -> throw fail(Code.PARTIAL_MARKUP);
            case EXAMPLE -> {
                inExample = true;
                cursor = end;
            }
            case XML -> beginCapture(new XmlCapture(stream));
            case NAME -> { return scanNamedCall(end, eof); }
        }
        return Step.ADVANCED;
    }

    private Step scanNamedCall(int end, boolean eof) {
        boolean parenthesized = raw.charAt(end - 1) == '(';
        if (parenthesized) {
            int next = skipSpace(end);
            if (next == raw.length()) return eof ? advance() : Step.NEED_MORE;
            if (raw.charAt(next) != '{') return advance();
        }
        String name = raw.substring(cursor, end - 1);
        beginCapture(new Capture.Bare(name, parenthesized, stream));
        // lookup{...} 保留左花括号。lookup({...}) 跳过左圆括号。
        cursor = parenthesized ? end : end - 1;
        return Step.ADVANCED;
    }

    private void beginCapture(Capture next) {
        flushText();
        capture = next;
    }

    private void consumeCapture() {
        if (cursor - pendingStart >= stream.limits.maxFragmentChars()) throw fail(Code.LIMIT);
        if (!capture.push(raw.charAt(cursor++))) return;

        List<Candidate> found = capture.found();
        if (found.isEmpty()) {
            // 普通 JSON 原样保留空格、键顺序和数值精度。
            clean.append(raw, pendingStart, cursor);
        } else {
            if (candidates.size() + found.size() > stream.limits.maxCalls()) throw fail(Code.LIMIT);
            candidates.addAll(found);
            hidden.add(new Span(pendingStart, cursor));
        }
        capture = null;
        pendingStart = cursor;
    }

    private void flushText() {
        clean.append(raw, pendingStart, cursor);
        pendingStart = cursor;
        int end = clean.length();
        // 代理项可能跨 JSON 增量。等待低代理项出现后再发出完整字符。
        if (end > emitted && Character.isHighSurrogate(clean.charAt(end - 1))) end--;
        if (end == emitted) return;
        String delta = clean.substring(emitted, end);
        Json.checkUnicode(delta);
        emitted = end;
        sink.accept(delta);
    }

    private boolean atWordBoundary() {
        if (cursor == 0) return true;
        char previous = raw.charAt(cursor - 1);
        return !Character.isLetterOrDigit(previous) && previous != '_' && previous != '-';
    }

    private int skipSpace(int offset) {
        int i = offset;
        while (i < raw.length() && Character.isWhitespace(raw.charAt(i))) {
            if (i - offset >= MAX_LOOKAHEAD) throw fail(Code.LIMIT);
            i++;
        }
        return i;
    }

    private Step scanExample(boolean eof) {
        if (raw.charAt(cursor) != '<') return advance();
        for (int i = 0; i < EXAMPLE_END.length(); i++) {
            if (cursor + i == raw.length()) return eof ? advance() : Step.NEED_MORE;
            if (raw.charAt(cursor + i) != EXAMPLE_END.charAt(i)) return advance();
        }
        inExample = false;
        cursor += EXAMPLE_END.length();
        return Step.ADVANCED;
    }

    private Step scanCodeDelimiter(char marker, boolean eof) {
        int end = cursor + 1;
        while (end < raw.length() && raw.charAt(end) == marker) {
            if (end - cursor >= MAX_LOOKAHEAD) throw fail(Code.LIMIT);
            end++;
        }
        if (end == raw.length() && !eof) return Step.NEED_MORE;

        int count = end - cursor;
        if (fenceLength == 0) {
            lineFence = atLineStart() && count >= 3;
            if (lineFence || marker == '`') {
                fenceChar = marker;
                fenceLength = count;
            }
        } else if (marker == fenceChar) {
            if (!lineFence && count == fenceLength) {
                fenceLength = 0;
            } else if (lineFence && atLineStart() && count >= fenceLength) {
                // 块级围栏结束标记后只能有空白，行内代码则要求相同长度。
                int next = end;
                while (next < raw.length() && (raw.charAt(next) == ' ' || raw.charAt(next) == '\t')) next++;
                if (next == raw.length() && !eof) return Step.NEED_MORE;
                if (next == raw.length() || isLineBreak(raw.charAt(next))) fenceLength = 0;
            }
        }
        cursor = end;
        return Step.ADVANCED;
    }

    private boolean atLineStart() {
        int left = cursor;
        while (left > 0 && cursor - left < 3 && raw.charAt(left - 1) == ' ') left--;
        return left == 0 || isLineBreak(raw.charAt(left - 1));
    }

    private static boolean isLineBreak(char c) {
        return c == '\r' || c == '\n';
    }
}
