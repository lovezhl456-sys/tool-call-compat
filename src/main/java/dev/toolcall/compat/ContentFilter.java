package dev.toolcall.compat;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static dev.toolcall.compat.ToolCallStream.*;
import static dev.toolcall.compat.ToolCallStream.Failure.fail;
import static dev.toolcall.compat.ToolMarkers.*;

/** 每片从上次停下的字符继续。能确定的正文立即交付，尚未判定的前缀留在原文中。 */
final class ContentFilter {
    private enum Step { ADVANCED, NEED_MORE }
    private record Span(int start, int end) {}

    private static final String EXAMPLE_END = "</example>";
    private static final int MAX_LOOKAHEAD = 512;
    private final CallContext context;
    private final Consumer<String> sink;
    private final boolean guarded;
    private final Prefix names;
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
    private boolean fencedExamples;

    ContentFilter(CallContext context, Consumer<String> sink, boolean guarded) {
        this.context = context;
        this.sink = sink;
        this.guarded = guarded;
        names = ToolMarkers.names(context.tools, guarded);
    }

    void allowFencedExamples() {
        if (!guarded) throw new IllegalStateException("Guarded mode only");
        fencedExamples = true;
    }

    void commitExamples(Result result) {
        if (!fencedExamples) return;
        if (result.kind() != Kind.TEXT) throw fail(Code.CONFLICT);
        if (!result.text().isEmpty()) sink.accept(result.text());
    }

    void accept(String text) {
        raw.append(text);
        // 技术讲解必须等到整轮结束，确认围栏已闭合、尾部无调用且没有混合的原生调用。
        if (!fencedExamples) scan(false);
    }

    String finish() {
        scan(true);
        if (guarded && capture != null) throw new BlockedText(BlockReason.PARTIAL_MARKUP);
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
        if (!guarded && context.tools.isEmpty()) cursor = raw.length();
        while (cursor < raw.length()) {
            // 在任何旁路和 JSON 捕获之前检查。命中即终止，不扫描同片尾句。
            if (guarded && !checkGuardedPrefix(raw, cursor, eof)) break;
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
        if (fencedExamples && (c == '`' || c == '~')) {
            int next = FencedExamples.end(raw, cursor, atLineStart(), context.limits.maxFragmentChars(), this::checkJsonText);
            if (next > cursor) {
                cursor = next;
                return Step.ADVANCED;
            }
        }
        if (!guarded) {
            if (c == '`' || c == '~') return scanCodeDelimiter(c, eof);
            if (fenceLength > 0) return advance();
            if (inExample) return scanExample(eof);
            if (c == '<') return scanPrefix(TAGS, eof);
            if (names.startsWith(c) && nameBoundary(raw, cursor)) return scanPrefix(names, eof);
        }
        if (c == '{' || c == '[') return scanJsonStart(c, eof);
        return advance();
    }

    /** 返回 false 时必须保留当前位置，等下一片消除歧义。 */
    private boolean checkGuardedPrefix(CharSequence text, int start, boolean eof) {
        char first = text.charAt(start);
        // JSON 数组的括号先由捕获器处理，解码后的字符串仍走相同检查。
        boolean bracket = (first == '[' || first == ']') && (capture == null || text != raw);
        boolean tag = first == '<' || first == '&' || bracket;
        if (first == 't' && nameBoundary(text, start)
                && !checkRecipient(text, start, eof, "to=", RECIPIENT_END)) return false;
        if (first == '<' && !checkRecipient(text, start, eof, "<|message_model|>", INVOCATION_END)) return false;
        if (first == '&' && !checkRecipient(text, start, eof, "&lt;|message_model|&gt;", INVOCATION_END)) return false;
        if (!tag && (!names.startsWith(first) || !nameBoundary(text, start))) return true;
        Prefix node = (tag ? GUARDED_TAGS : names).match(text, start);
        if (node == null) return true;
        if (node.type() == null) {
            if (!eof) return false;
            // 普通工具名、单独的 & 或未拼完整的实体不算工具标记。
            if (!tag || (first == '&' && text.length() - start < 4) || (bracket && text.length() - start < 4)) return true;
            if (NEUTRAL_TOKENS.contains(text.subSequence(start, text.length()).toString())) return true;
            throw block(BlockReason.PARTIAL_MARKUP);
        }
        if (tag) throw block(BlockReason.TOOL_MARKUP);
        int delimiter = skipSpace(text, start + node.length() - 1);
        if (delimiter == text.length()) return eof;
        char next = text.charAt(delimiter);
        if (next == '(' || next == '{') throw block(BlockReason.NAMED_CALL);
        return true;
    }

    // 某些路由格式把函数名夹在标记中。必须同时看到专用尾标，普通 to= 和模型消息照常透传。
    private boolean checkRecipient(CharSequence text, int at, boolean eof, String head, List<String> tails) {
        for (int i = 0; i < head.length(); i++) {
            if (at == text.length()) return eof;
            if (text.charAt(at++) != head.charAt(i)) return true;
        }
        int start = at;
        while (at < text.length() && at - start < 128) {
            char c = text.charAt(at);
            if (!Character.isLetterOrDigit(c) && "_.:-".indexOf(c) < 0) break;
            at++;
        }
        if (at == text.length()) return eof;
        if (at == start) return true;
        for (String tail : tails) {
            int i = 0;
            while (i < tail.length() && at + i < text.length() && text.charAt(at + i) == tail.charAt(i)) i++;
            if (i == tail.length()) throw block(BlockReason.TOOL_MARKUP);
            if (at + i == text.length() && !eof) return false;
        }
        return true;
    }

    private BlockedText block(BlockReason reason) {
        // 捕获中的 JSON 尚未确定是否含工具，不能把其中任何字符发给下游。
        if (capture == null) flushText();
        return new BlockedText(reason);
    }

    private boolean nameBoundary(CharSequence text, int start) {
        if (start == 0) return true;
        char previous = text.charAt(start - 1);
        // 中文与 ASCII 工具名之间常常没有空格。
        if (guarded && previous > 127) return true;
        return !Character.isLetterOrDigit(previous) && previous != '_' && previous != '-';
    }

    private Step advance() {
        cursor++;
        return Step.ADVANCED;
    }

    private Step scanJsonStart(char opening, boolean eof) {
        int next = skipSpace(raw, cursor + 1);
        if (next == raw.length()) return eof ? advance() : Step.NEED_MORE;
        // Python 风格 [foo(...)]：如果起始名称可能匹配本次工具，连同左括号一起暂存。
        if (guarded && opening == '[' && names.startsWith(raw.charAt(next))
                && !checkGuardedPrefix(raw, next, eof)) return Step.NEED_MORE;
        // 裸 JSON 只检查非空对象和以对象开头的数组。
        char expected = opening == '{' ? '"' : '{';
        if (raw.charAt(next) != expected) return advance();
        beginCapture(guarded ? new GuardedJson(this::checkJsonText) : new Capture.Bare(null, false, context));
        return Step.ADVANCED;
    }

    private void checkJsonText(String decoded) {
        for (int i = 0; i < decoded.length(); i++) checkGuardedPrefix(decoded, i, true);
    }

    private Step scanPrefix(Prefix root, boolean eof) {
        Prefix node = root.match(raw, cursor);
        // 只放行一个起点。比如 <<to 的第二个小于号可能仍然是标签开头。
        if (node == null) return advance();
        if (node.type() == null) {
            if (!eof) return Step.NEED_MORE;
            if (root == TAGS && raw.length() - cursor >= 3) throw fail(Code.PARTIAL_MARKUP);
            return advance();
        }
        int end = cursor + node.length();
        switch (node.type()) {
            case ORPHAN -> throw fail(Code.PARTIAL_MARKUP);
            case EXAMPLE -> {
                inExample = true;
                cursor = end;
            }
            case XML -> beginCapture(new XmlCapture(context));
            case NAME -> { return scanNamedCall(end, eof); }
        }
        return Step.ADVANCED;
    }

    private Step scanNamedCall(int end, boolean eof) {
        boolean parenthesized = raw.charAt(end - 1) == '(';
        if (parenthesized) {
            int next = skipSpace(raw, end);
            if (next == raw.length()) return eof ? advance() : Step.NEED_MORE;
            if (raw.charAt(next) != '{') return advance();
        }
        String name = raw.substring(cursor, end - 1);
        beginCapture(new Capture.Bare(name, parenthesized, context));
        // lookup{...} 保留左花括号。lookup({...}) 跳过左圆括号。
        cursor = parenthesized ? end : end - 1;
        return Step.ADVANCED;
    }

    private void beginCapture(Capture next) {
        flushText();
        capture = next;
    }

    private void consumeCapture() {
        if (cursor - pendingStart >= context.limits.maxFragmentChars()) throw fail(Code.LIMIT);
        if (!capture.push(raw.charAt(cursor++))) return;

        List<Candidate> found = capture.found();
        if (found.isEmpty()) {
            // 普通 JSON 原样保留空格、键顺序和数值精度。
            clean.append(raw, pendingStart, cursor);
        } else {
            if (candidates.size() + found.size() > context.limits.maxCalls()) throw fail(Code.LIMIT);
            candidates.addAll(found);
            hidden.add(new Span(pendingStart, cursor));
        }
        capture = null;
        pendingStart = cursor;
    }

    private void flushText() {
        clean.append(raw, pendingStart, cursor);
        pendingStart = cursor;
        if (fencedExamples) return;
        int end = clean.length();
        // 代理项可能跨 JSON 增量。等待低代理项出现后再发出完整字符。
        if (end > emitted && Character.isHighSurrogate(clean.charAt(end - 1))) end--;
        if (end == emitted) return;
        String delta = clean.substring(emitted, end);
        Json.checkUnicode(delta);
        emitted = end;
        sink.accept(delta);
    }

    private static int skipSpace(CharSequence text, int offset) {
        int i = offset;
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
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
