package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.function.Consumer;

import static dev.toolcall.compat.ToolCallStream.*;

/** 严格模式只检查正文里的 JSON，不尝试从中构造调用，也不读取原生工具参数。 */
final class GuardedJson implements Capture {
    private final Balance balance = new Balance();
    private final StringBuilder data = new StringBuilder();
    private final Consumer<String> checkText;

    GuardedJson(Consumer<String> checkText) {
        this.checkText = checkText;
    }

    @Override
    public boolean push(char character) {
        data.append(character);
        return balance.push(character);
    }

    @Override
    public List<Candidate> found() {
        check(Json.parse(data.toString(), Code.BAD_ARGUMENTS), checkText);
        return List.of();
    }

    static void check(JsonNode value, Consumer<String> checkText) {
        if (value.isObject()) {
            if (value.has("tool_calls") || value.has("tool_call") || value.has("function_call")
                    || (value.has("name") && value.has("arguments"))) {
                throw new BlockedText(BlockReason.TOOL_JSON);
            }
            for (var field : value.properties()) {
                checkText.accept(field.getKey());
                check(field.getValue(), checkText);
            }
        } else if (value.isArray()) {
            value.forEach(item -> check(item, checkText));
        } else if (value.isTextual()) {
            // JSON 解码后才能识别用 Unicode 转义拼成的标记。
            checkText.accept(value.textValue());
        }
    }
}
