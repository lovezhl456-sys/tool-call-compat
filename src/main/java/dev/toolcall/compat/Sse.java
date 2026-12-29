package dev.toolcall.compat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.function.Predicate;

import static dev.toolcall.compat.ToolCallStream.*;
import static dev.toolcall.compat.ToolCallStream.Failure.fail;

/** 先识别行末字节，再对整行严格解码。网络分块可以落在 UTF-8 字符或 CRLF 的中间。 */
final class Sse {
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private final StringBuilder data = new StringBuilder();
    private final Predicate<String> onEvent;
    private boolean afterCarriageReturn;
    private boolean firstLine = true;

    private Sse(Predicate<String> onEvent) {
        this.onEvent = onEvent;
    }

    /** onEvent 返回 true 表示已见协议终态，可以立即停止读流。 */
    static void read(InputStream input, int maxBytes, Predicate<String> onEvent) throws IOException {
        var decoder = new Sse(onEvent);
        byte[] block = new byte[8192];
        long total = 0;
        int count;
        while ((count = input.read(block)) >= 0) {
            total += count;
            if (total > maxBytes) throw fail(Code.LIMIT);
            for (int i = 0; i < count; i++) {
                if (decoder.acceptByte(block[i])) return;
            }
        }
        // EOF 不能代替事件末尾的空行。
        if (!decoder.data.isEmpty() || decoder.line.size() > 0) throw fail(Code.INCOMPLETE);
    }

    private boolean acceptByte(byte value) {
        boolean secondHalfOfCrlf = afterCarriageReturn && value == '\n';
        afterCarriageReturn = value == '\r';
        if (secondHalfOfCrlf) return false;
        if (value == '\r' || value == '\n') return acceptLine(decodeLine());
        line.write(value);
        return false;
    }

    private String decodeLine() {
        try {
            var bytes = ByteBuffer.wrap(line.toByteArray());
            String text = StandardCharsets.UTF_8.newDecoder().decode(bytes).toString();
            line.reset();
            if (firstLine && text.startsWith("\uFEFF")) text = text.substring(1);
            firstLine = false;
            return text;
        } catch (CharacterCodingException ignored) {
            throw fail(Code.PROTOCOL);
        }
    }

    private boolean acceptLine(String text) {
        if (text.isEmpty()) return dispatch();

        // 同一事件内的 data 用换行连接。只去掉冒号后的第一个空格。
        if (text.equals("data")) {
            data.append('\n');
        } else if (text.startsWith("data:")) {
            int start = text.startsWith("data: ") ? "data: ".length() : "data:".length();
            data.append(text, start, text.length()).append('\n');
        }
        // 注释心跳、id、retry、event 不属于模型 JSON。
        return false;
    }

    private boolean dispatch() {
        if (data.isEmpty()) return false;
        String event = data.substring(0, data.length() - 1);
        data.setLength(0);
        return onEvent.test(event);
    }
}
