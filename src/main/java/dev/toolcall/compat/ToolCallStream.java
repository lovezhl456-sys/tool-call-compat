package dev.toolcall.compat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.Serial;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import static dev.toolcall.compat.ToolCallStream.Failure.fail;

/**
 * 一次模型生成一个实例，按到达顺序单线程调用。回调只接收暂定的正文增量，
 * 仍可能含有用户数据。业务提交须等到终态校验成功。该类不发送网络请求，不持有密钥，不执行工具。
 */
public final class ToolCallStream {
    public enum Protocol { CHAT, RESPONSES }

    /** REVIEW 表示仅从正文恢复出候选。只有 NATIVE 提供原生调用 ID。 */
    public enum Kind { TEXT, NATIVE, REVIEW }

    public enum Code {
        PROTOCOL, INCOMPLETE, LIMIT, REFUSAL, UPSTREAM, FINISH_REASON,
        BAD_ID, BAD_ARGUMENTS, UNLISTED_TOOL, CONFLICT, PARTIAL_MARKUP, UNSUPPORTED_SCHEMA
    }
    public enum Notice {
        EMPTY_DELTA_ID, IMPLICIT_INDEX, STOP_WITH_CALLS, MIRRORED_TEXT, TEXT_CANDIDATE,
        AMBIGUOUS_PARAMETER, DUPLICATE_DELTA_INDEX
    }

    /** 正文中的阻断信号。PARTIAL_MARKUP 表示流结束时仍无法排除的残片。 */
    public enum BlockReason { TOOL_MARKUP, TOOL_JSON, NAMED_CALL, PARTIAL_MARKUP }

    /** 严格模式已经停止本次生成。只携带原因，不提供原文、候选或执行授权。 */
    public static final class BlockedText extends RuntimeException {
        private final BlockReason reason;

        BlockedText(BlockReason reason) {
            super("Blocked text: " + reason.name());
            this.reason = reason;
        }

        public BlockReason reason() { return reason; }
    }

    /** 不拼接原始响应或上游异常，避免在日志中产生参数、密钥或推理原文。 */
    public static final class Failure extends IllegalArgumentException {
        // 保持 0.4.0 和 0.4.1 的序列化标识，避免包内工厂方法改变默认值。
        @Serial
        private static final long serialVersionUID = -7316810118993127258L;
        private final Code code;

        Failure(Code code) {
            super("Tool stream: " + code.name());
            this.code = code;
        }

        static Failure fail(Code code) { return new Failure(code); }

        public Code code() { return code; }
    }

    /** 仅来自原生字段。调用者仍须做权限、完整参数 Schema 与幂等校验。 */
    public record Call(String id, String name, String arguments) {
        @Override
        public String toString() { return "Call[redacted]"; }
    }

    /** 正文恢复结果没有原生调用 ID，也不会被写回原生调用数组。 */
    public record Candidate(String format, String name, String arguments) {
        // 公开构造器允许调用方自定义 format，摘要也不能直接输出该值。
        @Override
        public String toString() { return "Candidate[redacted]"; }
    }

    /**
     * responseJson 为同协议终态，命中的工具标记已从正文移除。
     * 其中可能有工具参数、reasoning_content 或 encrypted_content，只限本轮续传。
     * 摘要不会打印这些字段，但序列化整个结果会读取它们，不能当成脱敏日志。
     */
    public record Result(Kind kind, String text, List<Call> calls, List<Candidate> candidates,
                         Set<Notice> notices, String responseJson) {
        public Result {
            calls = List.copyOf(calls);
            candidates = List.copyOf(candidates);
            notices = Set.copyOf(notices);
        }

        @Override
        public String toString() {
            return "Result[" + kind + ", calls=" + calls.size() + ", candidates=" + candidates.size() + "]";
        }
    }

    /** 分别限制每轮输入字节数、单段工具内容的 UTF-16 长度和调用个数。 */
    public record Limits(int maxBytes, int maxFragmentChars, int maxCalls) {
        public static final Limits DEFAULT = new Limits(1024 * 1024, 64 * 1024, 32);

        public Limits {
            if (maxBytes < 1 || maxFragmentChars < 1 || maxCalls < 1 || maxCalls > 1024) {
                throw new IllegalArgumentException("limits");
            }
        }
    }

    private enum State { NEW, STREAMING, CLOSED }

    private final CallContext context;
    private final ContentFilter filter;
    private final ProtocolFrames frames;
    private State state = State.NEW;
    private long receivedBytes;

    public ToolCallStream(Protocol protocol, Set<String> tools, Consumer<String> onText) {
        this(protocol, tools, onText, Limits.DEFAULT);
    }

    public ToolCallStream(Protocol protocol, Set<String> tools, Consumer<String> onText, Limits limits) {
        this(protocol, tools, onText, limits, false);
    }

    /** 严格模式。命中工具正文时抛出 BlockedText，已回调的前缀无法撤回。 */
    public static ToolCallStream guarded(Protocol protocol, Set<String> tools, Consumer<String> onText) {
        return guarded(protocol, tools, onText, Limits.DEFAULT);
    }

    /** 使用指定限制。取消请求、关闭输入流和选择备用模型仍由调用方负责。 */
    public static ToolCallStream guarded(Protocol protocol, Set<String> tools, Consumer<String> onText, Limits limits) {
        return new ToolCallStream(protocol, tools, onText, limits, true);
    }

    private ToolCallStream(Protocol protocol, Set<String> tools, Consumer<String> onText, Limits limits, boolean guarded) {
        Objects.requireNonNull(protocol);
        context = new CallContext(tools, limits);
        filter = new ContentFilter(context, Objects.requireNonNull(onText), guarded);
        frames = switch (protocol) {
            case CHAT -> new ChatFrames(context, filter);
            case RESPONSES -> new ResponseFrames(context, filter);
        };
    }

    /** 明确接受由 text 和 think 部件组成的 Chat content 数组。默认仍只接收字符串或空内容。 */
    public ToolCallStream allowChatParts() {
        chatBeforeInput().allowParts();
        return this;
    }

    /**
     * 仅供宿主明确授权的纯文字技术讲解使用。只识别完整行围栏内的示例，
     * 保留围栏外的严格检查，终态验证通过后才一次性交付原文。此选项禁止本轮原生调用。
     * 请勿根据模型返回的内容自行开启，也不适合播报或处理业务写入。
     */
    public ToolCallStream allowFencedExamples() {
        checkEmpty();
        filter.allowFencedExamples();
        return this;
    }

    private ChatContent chatBeforeInput() {
        checkEmpty();
        if (!(frames instanceof ChatFrames chat)) throw new IllegalStateException("Chat only");
        return chat.content;
    }

    /**
     * 对确定将推理放在正文开头的 Chat 服务，显式拆分首个完整的 &lt;think&gt; 或 &lt;seed:think&gt; 段。
     * 在输入任何事件前调用。推理只进入 responseJson 的 reasoning_content。
     * 正文中的普通示例不自动开启此选项，未闭合的推理段不能产生有效终态。
     */
    public ToolCallStream separateLeadingThink() {
        chatBeforeInput().separateLeadingThink();
        return this;
    }

    /** 已有 SSE 模块从此处接入，一次传入完整事件的 data，保留 [DONE]。 */
    public void acceptData(String data) {
        checkOpen();
        try {
            countBytes(data);
            state = State.STREAMING;
            if (data.isBlank()) return; // 兼容使用空 data 作为保活的上游
            if (data.equals("[DONE]")) {
                frames.onDoneMarker();
                return;
            }
            frames.accept(parseEnvelope(data));
        } catch (RuntimeException ex) {
            state = State.CLOSED;
            throw ex;
        }
    }

    /** 在 SSE 事件源结束时调用。缺失协议终态时不会返回半条调用。 */
    public Result finish() {
        checkOpen();
        state = State.CLOSED;
        return normalize(frames.finish(), true);
    }

    /** 从 HTTP 响应体读取标准 SSE。调用者负责超时、取消与关闭传入流。 */
    public Result readSse(InputStream input) throws IOException {
        checkEmpty();
        try {
            // 按协议终态收束，无需等待上游断开长连接。
            Sse.read(input, context.limits.maxBytes(), data -> {
                acceptData(data);
                return frames.complete();
            });
            return finish();
        } finally {
            state = State.CLOSED;
        }
    }

    /** 非流式响应和流式响应共享工具校验、正文识别与去重。 */
    public Result readJson(String json) {
        checkEmpty();
        state = State.CLOSED;
        countBytes(json);
        return normalize(parseEnvelope(json), false);
    }

    private static ObjectNode parseEnvelope(String json) {
        ObjectNode envelope = Json.object(json, Code.PROTOCOL);
        if (envelope.hasNonNull("error")) throw fail(Code.UPSTREAM);
        return envelope;
    }

    private void countBytes(String value) {
        if (value.length() > context.limits.maxBytes()) throw fail(Code.LIMIT);
        // 已解帧的 data 按相邻事件间一个分隔字节计数，空事件也消耗预算。
        if (state == State.STREAMING) receivedBytes++;
        receivedBytes += value.getBytes(StandardCharsets.UTF_8).length;
        if (receivedBytes > context.limits.maxBytes()) throw fail(Code.LIMIT);
    }

    private void checkOpen() {
        if (state == State.CLOSED) throw new IllegalStateException("Stream closed");
    }

    private void checkEmpty() {
        checkOpen();
        if (state == State.STREAMING) throw new IllegalStateException("Stream already started");
    }

    private Result normalize(ObjectNode response, boolean streamed) {
        List<Call> calls = new ArrayList<>();
        frames.normalize(response, calls, streamed);
        List<Candidate> candidates = filter.candidates();
        Kind kind = classify(calls, candidates);
        var result = new Result(kind, filter.text(), calls, candidates, context.notices(), response.toString());
        filter.commitExamples(result);
        return result;
    }

    private Kind classify(List<Call> calls, List<Candidate> candidates) {
        if (candidates.isEmpty()) return calls.isEmpty() ? Kind.TEXT : Kind.NATIVE;
        if (calls.isEmpty()) {
            context.note(Notice.TEXT_CANDIDATE);
            return Kind.REVIEW;
        }

        // 混合输出允许原生调用有额外项，但每个候选都必须独占一条匹配的原生调用。
        List<Call> remaining = new ArrayList<>(calls);
        for (Candidate candidate : candidates) {
            JsonNode arguments = Json.arguments(candidate.arguments());
            var mirror = remaining.stream()
                    .filter(call -> call.name().equals(candidate.name()))
                    .filter(call -> Json.arguments(call.arguments()).equals(arguments))
                    .findFirst()
                    .orElseThrow(() -> fail(Code.CONFLICT));
            remaining.remove(mirror);
        }
        context.note(Notice.MIRRORED_TEXT);
        return Kind.NATIVE;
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
            if (!expected.name().equals(actual.name())) return false;
            if (!Json.arguments(expected.arguments()).equals(Json.arguments(actual.arguments()))) return false;
        }
        return true;
    }
}
