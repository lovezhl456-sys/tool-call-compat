package dev.toolcall.compat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.function.Predicate;

import static dev.toolcall.compat.ToolCallStream.*;

/** 先按字节识别 CR/LF，再对完整的行做严格 UTF-8 解码，避免切断多字节字符。 */
final class Sse {
    private Sse() {}

    static void read(InputStream input, int maxBytes, Predicate<String> complete) throws IOException {
        byte[] block = new byte[8192];
        var line = new java.io.ByteArrayOutputStream();
        var data = new StringBuilder();
        long total = 0;
        boolean cr = false, first = true;
        int count;
        while ((count = input.read(block)) >= 0) {
            if ((total += count) > maxBytes) throw fail(Code.LIMIT);
            for (int i = 0; i < count; i++) {
                byte b = block[i];
                boolean skip = cr && b == '\n';
                cr = b == '\r';
                if (skip) continue;
                if (!cr && b != '\n') {
                    line.write(b);
                    continue;
                }
                String s;
                try {
                    s = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(line.toByteArray())).toString();
                } catch (CharacterCodingException e) {
                    throw fail(Code.PROTOCOL);
                }
                line.reset();
                if (first && s.startsWith("\uFEFF")) s = s.substring(1);
                first = false;
                if (s.isEmpty()) {
                    if (!data.isEmpty()) {
                        if (complete.test(data.substring(0, data.length() - 1))) return;
                        data.setLength(0);
                    }
                } else if (s.equals("data") || s.startsWith("data:")) {
                    int start = s.startsWith("data: ") ? 6 : Math.min(s.length(), 5);
                    data.append(s, start, s.length()).append('\n');
                }
                // 注释心跳、id、retry、event 不属于模型 JSON。
            }
        }
        if (!data.isEmpty() || line.size() > 0) throw fail(Code.INCOMPLETE);
    }
}
