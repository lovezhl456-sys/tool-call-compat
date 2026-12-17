package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 一次模型生成一个实例，按到达顺序单线程调用。回调只接收可展示的增量文本，
 * 业务提交须等到 finish 成功。该类不发送网络请求，不持有密钥，不执行工具。
 */
public final class ToolCallStream {
    public enum Protocol { CHAT, RESPONSES }
    public enum Kind { TEXT, NATIVE, REVIEW }
    public enum Code {
        PROTOCOL, INCOMPLETE, LIMIT, REFUSAL, UPSTREAM, FINISH_REASON,
        BAD_ID, BAD_ARGUMENTS, UNLISTED_TOOL, CONFLICT, PARTIAL_MARKUP
    }
    public enum Notice {
        EMPTY_DELTA_ID, IMPLICIT_INDEX, STOP_WITH_CALLS, MIRRORED_TEXT, TEXT_CANDIDATE
    }

    /** 不拼接原始响应或上游异常，避免在日志中产生参数、密钥或推理原文。 */
    public static final class Failure extends IllegalArgumentException {
        private final Code code;

        Failure(Code code) {
            super("Tool stream: " + code.name());
            this.code = code;
        }

        public Code code() { return code; }
    }

    /** 仅来自原生字段。调用者仍须做权限、完整参数 Schema 与幂等校验。 */
    public record Call(String id, String name, String arguments) {
        @Override public String toString() { return "Call[redacted]"; }
    }

    /** 正文恢复结果没有原生调用 ID，也不会被写回原生调用数组。 */
    public record Candidate(String format, String name, String arguments) {
        @Override public String toString() { return "Candidate[" + format + "]"; }
    }

    /**
     * responseJson 为去掉泄漏片段后的同协议终态，可供调用方的适配器消费。
     * 其中可能有 reasoning_content 或加密推理项，只限本轮续传，不要记录。
     */
    public record Result(Kind kind, String text, List<Call> calls, List<Candidate> candidates,
                         Set<Notice> notices, String responseJson) {
        public Result {
            calls = List.copyOf(calls);
            candidates = List.copyOf(candidates);
            notices = Set.copyOf(notices);
        }
        @Override public String toString() {
            return "Result[" + kind + ", calls=" + calls.size() + ", candidates=" + candidates.size() + "]";
        }
    }

    public record Limits(int maxBytes, int maxFragmentChars, int maxCalls) {
        public static final Limits DEFAULT = new Limits(1024 * 1024, 64 * 1024, 32);
        public Limits {
            if (maxBytes < 1 || maxFragmentChars < 1 || maxCalls < 1 || maxCalls > 1024)
                throw new IllegalArgumentException("limits");
        }
    }

    final Set<String> tools;
    final Limits limits;
    final Set<Notice> notices = new LinkedHashSet<>();
    private final Protocol protocol;
    private final ContentFilter filter;
    private final ChatFrames chat;
    private final ResponseFrames responses;
    private boolean closed;
    private boolean streamStarted;
    private long bytes;

    public ToolCallStream(Protocol protocol, Set<String> tools, Consumer<String> onText) {
        this(protocol, tools, onText, Limits.DEFAULT);
    }

    public ToolCallStream(Protocol protocol, Set<String> tools, Consumer<String> onText, Limits limits) {
        this.protocol = Objects.requireNonNull(protocol);
        this.tools = Set.copyOf(tools);
        if (this.tools.size() > 1024 || this.tools.stream().anyMatch(s -> !s.matches("[a-zA-Z0-9_.:-]{1,128}")))
            throw new IllegalArgumentException("tool names");
        this.limits = Objects.requireNonNull(limits);
        filter = new ContentFilter(this, Objects.requireNonNull(onText));
        chat = protocol == Protocol.CHAT ? new ChatFrames(this) : null;
        responses = protocol == Protocol.RESPONSES ? new ResponseFrames(this) : null;
    }

    /** 已有 SSE 模块从此处接入，一次传入完整事件的 data，保留 [DONE]。 */
    public void acceptData(String data) {
        checkOpen();
        try {
            streamStarted = true;
            account(data);
            if (data.isBlank()) return; // 兼容使用空 data 作为保活的上游
            if (data.equals("[DONE]")) {
                if (chat != null) chat.done();
                else if (!responses.completed()) throw fail(Code.INCOMPLETE);
                return;
            }
            ObjectNode event = Json.object(data, Code.PROTOCOL);
            if (event.hasNonNull("error")) throw fail(Code.UPSTREAM);
            if (chat != null) chat.delta(event);
            else responses.delta(event);
        } catch (RuntimeException ex) {
            closed = true;
            throw ex;
        }
    }

    /** 在 SSE 事件源结束时调用。缺失协议终态时不会返回半条调用。 */
    public Result finish() {
        checkOpen();
        closed = true;
        ObjectNode response = chat != null ? chat.finish() : responses.finish();
        return normalize(response, true);
    }

    /** 从 HTTP 响应体读取标准 SSE。调用者负责超时、取消与关闭传入流。 */
    public Result readSse(InputStream input) throws IOException {
        checkEmpty();
        try {
            // 按协议终态收束，无需等待上游断开长连接。
            Sse.read(input, limits.maxBytes, data -> {
                acceptData(data);
                return data.equals("[DONE]") || (responses != null && responses.completed());
            });
            return finish();
        } finally {
            closed = true;
        }
    }

    /** 非流式响应和流式响应共享工具校验、正文识别与去重。 */
    public Result readJson(String json) {
        checkEmpty();
        closed = true;
        account(json);
        ObjectNode response = Json.object(json, Code.PROTOCOL);
        if (response.hasNonNull("error")) throw fail(Code.UPSTREAM);
        return normalize(response, false);
    }

    private void account(String value) {
        if (value.length() > limits.maxBytes ||
                (bytes += value.getBytes(StandardCharsets.UTF_8).length + 1L) > (long) limits.maxBytes + 1)
            throw fail(Code.LIMIT);
    }

    private void checkOpen() {
        if (closed) throw new IllegalStateException("Stream closed");
    }

    private void checkEmpty() {
        checkOpen();
        if (streamStarted) throw new IllegalStateException("Stream already started");
    }

    void text(String delta) { filter.accept(delta); }

    private Result normalize(ObjectNode response, boolean streamed) {
        List<Call> calls = new ArrayList<>();
        if (protocol == Protocol.CHAT) chat.normalize(response, calls, streamed);
        else responses.normalize(response, calls, streamed);
        var candidates = filter.candidates();
        if (!candidates.isEmpty()) {
            if (calls.isEmpty()) {
                notices.add(Notice.TEXT_CANDIDATE);
            } else {
                // 一一消耗匹配，不能把一条原生调用当成无限个正文片段的凭据。
                List<Call> remaining = new ArrayList<>(calls);
                for (Candidate candidate : candidates) {
                    JsonNode args = Json.arguments(candidate.arguments());
                    Call mirror = remaining.stream().filter(c -> c.name().equals(candidate.name())
                            && Json.arguments(c.arguments()).equals(args)).findFirst().orElseThrow(() -> fail(Code.CONFLICT));
                    remaining.remove(mirror);
                }
                notices.add(Notice.MIRRORED_TEXT);
            }
        }
        Kind kind = !calls.isEmpty() ? Kind.NATIVE : candidates.isEmpty() ? Kind.TEXT : Kind.REVIEW;
        return new Result(kind, filter.text(), calls, candidates, notices, response.toString());
    }

    String cleanRange(int from, int to) { return filter.cleanRange(from, to); }
    String finishText() { return filter.finish(); }

    void nativeCall(List<Call> calls, JsonNode id, JsonNode name, JsonNode arguments) {
        if (calls.size() >= limits.maxCalls) throw fail(Code.LIMIT);
        if (id == null || !id.isTextual() || id.asText().isBlank() ||
                id.asText().getBytes(StandardCharsets.UTF_8).length > 256 ||
                calls.stream().anyMatch(c -> c.id().equals(id.asText()))) throw fail(Code.BAD_ID);
        if (name == null || !name.isTextual() || !tools.contains(name.asText())) throw fail(Code.UNLISTED_TOOL);
        if (arguments == null || !arguments.isTextual()) throw fail(Code.BAD_ARGUMENTS);
        if (arguments.textValue().length() > limits.maxFragmentChars) throw fail(Code.LIMIT);
        Json.arguments(arguments.textValue());
        calls.add(new Call(id.asText(), name.asText(), arguments.textValue()));
    }

    /**
     * 独立复核用。一批正文候选必须与另一次请求的原生调用在数量、顺序、名称和参数上逐项相符。
     * 不把原文或模型给出的 ID 当成授权依据。该检查不能替代调用方的权限策略。
     */
    public static boolean matches(List<Candidate> candidates, List<Call> nativeCalls) {
        if (candidates.isEmpty() || candidates.size() != nativeCalls.size()) return false;
        for (int i = 0; i < candidates.size(); i++) {
            var expected = candidates.get(i);
            var actual = nativeCalls.get(i);
            if (!expected.name().equals(actual.name()) ||
                    !Json.arguments(expected.arguments()).equals(Json.arguments(actual.arguments()))) return false;
        }
        return true;
    }

    static Failure fail(Code code) { return new Failure(code); }
}
