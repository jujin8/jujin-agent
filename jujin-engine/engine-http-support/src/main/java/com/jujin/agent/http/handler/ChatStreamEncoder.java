package com.jujin.agent.http.handler;

import com.jujin.agent.harness.loop.TurnFactory;
import com.jujin.agent.runtime.core.AgentCitation;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.sse.SseEvent;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 把 Agent 的会话事件翻译成 V1 的单请求 SSE 契约。
 *
 * <p>输入是 {@link EventProtocol.Envelope}（已经写盘/广播过的同一份事件），输出是
 * {@link SseEvent}。翻译层只做三件事：
 * <ul>
 *   <li>把 {@code model_delta} 包成 text 块生命周期；</li>
 *   <li>把工具事件原样映射为 {@code tool_started}/{@code tool_finished}；</li>
 *   <li>本轮结束后补 citation 与 {@code turn_end}。</li>
 * </ul>
 *
 * <p>它不执行 Turn，也不决定业务成败；end 由 {@code TurnOutcome} 给出，避免把
 * {@code turn_state IDLE} 误当成“回答完整”。
 */
final class ChatStreamEncoder {

    private final String turnId;
    private final String sessionId;
    private final String requestId;
    private final Consumer<SseEvent> sink;
    private final AtomicLong seq = new AtomicLong();
    private final AtomicBoolean finished = new AtomicBoolean();

    private boolean blockOpen;
    private boolean textStreamed;
    private int blockIndex = -1;
    private String stopReason;
    private String assistantStop;
    private String assistantKind;
    private String terminalError;
    private List<AgentCitation> citations = List.of();

    ChatStreamEncoder(String turnId, String sessionId, String requestId, Consumer<SseEvent> sink) {
        this.turnId = turnId;
        this.sessionId = sessionId;
        this.requestId = requestId;
        this.sink = sink;
    }

    /** 在 Turn 启动前写 turn_start；seq 从这里开始。 */
    void start() {
        var data = new LinkedHashMap<String, Object>();
        data.put("sessionId", sessionId);
        emit("turn_start", data);
    }

    /** 消费一条已经写成功的 Agent 事件。 */
    void accept(EventProtocol.Envelope envelope) {
        if (envelope == null || finished.get()) return;
        switch (envelope.type()) {
            case "model_delta" -> {
                String text = string(envelope.data().get("text"));
                if (text == null || text.isBlank()) return;
                ensureBlock();
                textStreamed = true;
                var data = new LinkedHashMap<String, Object>();
                data.put("index", blockIndex);
                data.put("delta", Map.of("type", "text_delta", "text", text));
                emit("content_block_delta", data);
            }
            case "model_responded" -> {
                closeBlock();
                var raw = envelope.data().get("citations");
                if (raw != null) citations = com.jujin.agent.runtime.core.AgentCitationRegistry
                    .fromMaps(raw);
            }
            case "answer_retracted" -> {
                // 已推给客户端的正文作废（缺证据 → 补工具 → 重写结论）：
                // 关掉当前块并显式告知客户端清空，随后用新的块继续流。
                closeBlock();
                textStreamed = false;
                var data = new LinkedHashMap<String, Object>();
                data.put("index", blockIndex);
                Object reason = envelope.data().get("reason");
                if (reason != null) data.put("reason", reason);
                emit("answer_retracted", data);
            }
            case "tool_started" -> {
                closeBlock();
                var data = new LinkedHashMap<String, Object>();
                data.put("toolCallId", string(envelope.data().get("toolCallId")));
                data.put("name", string(envelope.data().get("tool")));
                Object round = envelope.data().get("turn");
                if (round != null) data.put("round", round);
                emit("tool_started", data);
            }
            case "tool_finished" -> {
                closeBlock();
                var data = new LinkedHashMap<String, Object>();
                data.put("toolCallId", string(envelope.data().get("toolCallId")));
                data.put("name", string(envelope.data().get("tool")));
                data.put("status", wireToolStatus(string(envelope.data().get("status"))));
                data.put("ok", Boolean.TRUE.equals(envelope.data().get("ok")));
                Object elapsed = envelope.data().get("elapsedMs");
                if (elapsed != null) data.put("elapsedMs", elapsed);
                Object succeeded = envelope.data().get("succeeded");
                if (succeeded != null) data.put("succeeded", succeeded);
                Object failed = envelope.data().get("failed");
                if (failed != null) data.put("failed", failed);
                Object error = envelope.data().get("error");
                if (error != null) data.put("error", error);
                emit("tool_finished", data);
            }
            case "message" -> {
                if ("assistant".equals(string(envelope.data().get("role")))) {
                    var raw = envelope.data().get("citations");
                    if (raw != null) citations = com.jujin.agent.runtime.core.AgentCitationRegistry
                        .fromMaps(raw);
                    assistantStop = string(envelope.data().get("stop"));
                    assistantKind = string(envelope.data().get("kind"));
                }
            }
            case "finished" -> stopReason = string(envelope.data().get("reason"));
            case "assistant_status" -> {
                assistantStop = string(envelope.data().get("stop"));
                assistantKind = string(envelope.data().get("kind"));
                if ("ERROR".equals(assistantKind)) {
                    terminalError = "assistant_status=ERROR";
                }
            }
            case "turn_state" -> {
                Object error = envelope.data().get("error");
                if (error != null && !String.valueOf(error).isBlank()) {
                    terminalError = String.valueOf(error);
                }
            }
            default -> {
                // steer/context/grounding 等不是 V1 的公开事件；不把内部事件漏给 App。
            }
        }
    }

    /** 本轮执行结束：补 citation/turn_end，或发流中 error。 */
    void finish(TurnFactory.TurnOutcome outcome) {
        if (!finished.compareAndSet(false, true)) return;
        closeBlock();

        if (outcome == null) {
            emitError("INTERNAL", "没有返回本轮结果", false);
            return;
        }
        if (outcome.reason() != null) {
            String code = switch (outcome.reason()) {
                case BUSY -> "SESSION_BUSY";
                case APPROVAL_PENDING -> "AWAITING_APPROVAL";
                default -> "AGENT_BUSY";
            };
            emitError(code, outcome.error(),
                outcome.reason() == com.jujin.agent.harness.loop.RejectReason.BUSY);
            return;
        }
        if (outcome.error() != null) {
            emitError("INTERNAL", outcome.error(), false);
            return;
        }
        if (outcome.awaitingUser()) {
            emitError("AWAITING_USER", "V1 不支持在流中等待用户审批", false);
            return;
        }
        if (terminalError != null && outcome.aborted()) {
            emitError("ABORTED", terminalError, false);
            return;
        }
        if (terminalError != null && (outcome.text() == null || outcome.text().isBlank())
                && "ERROR".equals(assistantKind)) {
            emitError("INTERNAL", terminalError, false);
            return;
        }

        // 非流式模型/不走 model_delta 的实现：结束时至少把完整正文补成一个块，
        // 不能出现“turn_end 有文本、SSE 一个字都没有”。
        if (!textStreamed && outcome.text() != null && !outcome.text().isBlank()) {
            ensureBlock();
            var delta = new LinkedHashMap<String, Object>();
            delta.put("index", blockIndex);
            delta.put("delta", Map.of("type", "text_delta", "text", outcome.text()));
            emit("content_block_delta", delta);
            closeBlock();
        }

        citations = outcome.citations() == null || outcome.citations().isEmpty()
            ? citations : outcome.citations();
        for (var citation : citations) emitCitation(citation);

        String stop = wireStop(outcome.stop() == null ? assistantStop : outcome.stop());
        var data = new LinkedHashMap<String, Object>();
        data.put("sessionId", sessionId);
        data.put("stopReason", stop);
        data.put("incomplete", incomplete(stop));
        if (outcome.billing() == null) {
            data.put("usage", null);
        } else {
            data.put("usage", usageMap(outcome.billing().usage()));
            data.put("billing", outcome.billing().toMap());
            if (!outcome.billing().usageByModel().isEmpty()) {
                data.put("usageByModel", outcome.billing().usageByModel().stream().map(line -> {
                    var item = new LinkedHashMap<String, Object>();
                    item.put("model", line.model());
                    item.putAll(usageMap(line.usage()));
                    return item;
                }).toList());
            }
        }
        emit("turn_end", data);
    }

    /** 执行线程异常：发 error，不再发 turn_end。 */
    void fail(Throwable error) {
        if (!finished.compareAndSet(false, true)) return;
        closeBlock();
        String message = error == null || error.getMessage() == null
            ? "chat stream 执行失败" : error.getMessage();
        emitError("INTERNAL", message, false);
    }

    private void ensureBlock() {
        if (blockOpen) return;
        blockOpen = true;
        blockIndex++;
        var data = new LinkedHashMap<String, Object>();
        data.put("index", blockIndex);
        data.put("block", Map.of("type", "text"));
        emit("content_block_start", data);
    }

    private void closeBlock() {
        if (!blockOpen) return;
        blockOpen = false;
        var data = new LinkedHashMap<String, Object>();
        data.put("index", blockIndex);
        emit("content_block_stop", data);
    }

    private void emitCitation(AgentCitation citation) {
        if (citation == null || citation.url() == null || citation.url().isBlank()) return;
        var data = new LinkedHashMap<String, Object>();
        data.put("id", citation.id());
        data.put("url", citation.url());
        data.put("title", citation.title());
        data.put("siteName", citation.siteName());
        data.put("publishedAt", citation.publishedAt());
        data.put("summary", citation.summary());
        data.put("startIndex", citation.startIndex());
        data.put("endIndex", citation.endIndex());
        emit("citation", data);
    }

    private void emitError(String code, String message, boolean retryable) {
        var data = new LinkedHashMap<String, Object>();
        data.put("code", code);
        data.put("message", message == null ? "" : message);
        data.put("retryable", retryable);
        if (requestId != null && !requestId.isBlank()) data.put("requestId", requestId);
        emit("error", data);
    }

    private void emit(String type, Map<String, Object> data) {
        long s = seq.incrementAndGet();
        var payload = new LinkedHashMap<String, Object>();
        payload.put("v", 1);
        payload.put("seq", s);
        payload.put("type", type);
        payload.put("turnId", turnId);
        payload.put("at", System.currentTimeMillis());
        if (data != null) payload.putAll(data);
        sink.accept(new SseEvent(JsonUtils.toJson(payload), Long.toString(s), type, null));
    }

    private static Map<String, Object> usageMap(com.jujin.agent.runtime.core.ModelUsage u) {
        if (u == null) return Map.of();
        var m = new LinkedHashMap<String, Object>();
        m.put("inputTokens", u.inputTokens());
        m.put("outputTokens", u.outputTokens());
        m.put("cacheCreationTokens", u.cacheCreationTokens());
        m.put("cacheReadTokens", u.cacheReadTokens());
        return m;
    }

    private static String wireToolStatus(String status) {
        if (status == null || status.isBlank()) return "failed";
        return switch (status) {
            case "OK" -> "ok";
            case "PARTIAL" -> "partial";
            case "NEEDS_APPROVAL" -> "needs_approval";
            case "DENIED" -> "denied";
            default -> "failed";
        };
    }

    private static String wireStop(String stop) {
        if (stop == null || stop.isBlank()) return "end_turn";
        return switch (stop) {
            case "MAX_TOKENS" -> "max_tokens";
            case "REFUSAL" -> "refusal";
            case "MAX_TURNS" -> "max_turns";
            case "CONTEXT_OVERFLOW" -> "context_overflow";
            case "COMPACT_ERROR" -> "context_overflow";
            case "ABORTED" -> "aborted";
            default -> "end_turn";
        };
    }

    private static boolean incomplete(String stop) {
        return "max_tokens".equals(stop) || "max_turns".equals(stop)
            || "context_overflow".equals(stop) || "aborted".equals(stop);
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
