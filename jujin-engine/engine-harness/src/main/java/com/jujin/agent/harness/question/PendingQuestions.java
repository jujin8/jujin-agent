package com.jujin.agent.harness.question;

import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.event.SessionEventType;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 独立于一轮生命周期的用户问题。
 *
 * <p>问题不是审批：它不改变工具权限，也不把整轮状态卡成 {@code AWAITING_USER}。
 * 问题与回答都落进会话事件流，API 每次按事件流折叠出当前状态；不新增第二份
 * 会话元数据表。
 *
 * <p>回答会额外写一条 user 消息，下一轮模型能从正常历史里看到它；问题状态本身
 * 由 {@code question_answered} 事件表达。No auto-continue：用户答完后仍需主动
 * 发送下一条消息（或未来的显式 continuation），Stop 不会因为答题自动续跑。
 */
public final class PendingQuestions {

    public static final int MAX_OPTIONS = 6;
    public static final int MAX_OPTION_CHARS = 120;
    public static final int MAX_ANSWER_CHARS = 4_000;

    public enum Status { PENDING, ANSWERED, WITHDRAWN }

    /** 一个问题的当前投影。时间均为 epoch millis。 */
    public record Question(String questionId, String sessionId, String turnId,
                           String text, List<String> options, Status status,
                           String answer, long createdAt, long answeredAt) {
        public Question {
            options = options == null ? List.of() : List.copyOf(options);
            status = status == null ? Status.PENDING : status;
            text = text == null ? "" : text;
            answer = answer == null ? "" : answer;
        }

        public boolean pending() {
            return status == Status.PENDING;
        }

        public Map<String, Object> toMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("questionId", questionId);
            m.put("sessionId", sessionId);
            if (turnId != null && !turnId.isBlank()) m.put("turnId", turnId);
            m.put("text", text);
            m.put("options", options);
            m.put("status", status.name().toLowerCase(Locale.ROOT));
            if (!answer.isBlank()) m.put("answer", answer);
            m.put("createdAt", createdAt);
            if (answeredAt > 0) m.put("answeredAt", answeredAt);
            return Map.copyOf(m);
        }
    }

    public enum Outcome { OK, NOT_FOUND, NOT_PENDING, CONFLICT }

    public record Change(Outcome outcome, Question question) {
        public boolean ok() {
            return outcome == Outcome.OK;
        }
    }

    private final SessionStorePort store;
    private final SessionHub hub;

    @Inject
    public PendingQuestions(SessionStorePort store, SessionHub hub) {
        this.store = store;
        this.hub = hub;
    }

    /** 某会话的问题投影（按请求顺序）。 */
    public List<Question> list(String accountId, String sessionId, Status filter) {
        var byId = fold(accountId, sessionId);
        return byId.values().stream()
            .filter(q -> filter == null || q.status() == filter)
            .toList();
    }

    public Optional<Question> find(String accountId, String sessionId, String questionId) {
        if (questionId == null || questionId.isBlank()) return Optional.empty();
        return Optional.ofNullable(fold(accountId, sessionId).get(questionId));
    }

    /**
     * 回答一个问题。已用同一答案回答过时幂等返回 OK，不重复落盘；
     * 换答案则 CONFLICT，避免静默覆盖用户第一次的选择。
     */
    public synchronized Change answer(String accountId, String sessionId, String questionId,
                                      String answer) {
        String a = answer == null ? "" : answer.strip();
        if (a.isBlank()) return new Change(Outcome.NOT_PENDING, null);
        if (a.length() > MAX_ANSWER_CHARS) a = a.substring(0, MAX_ANSWER_CHARS);
        var found = find(accountId, sessionId, questionId);
        if (found.isEmpty()) return new Change(Outcome.NOT_FOUND, null);
        Question q = found.get();
        if (q.status() == Status.ANSWERED) {
            if (!q.answer().equals(a)) return new Change(Outcome.CONFLICT, q);
            // 上次可能在写 question_answered 后、写 user 消息前失败；重试补齐缺失消息。
            if (!hasAnswerMessage(accountId, sessionId, q.turnId(), a)) {
                recorder(accountId, sessionId).messageStrict("user", "[用户回答] " + a,
                    java.util.List.of(), "", "", true, q.turnId());
            }
            return new Change(Outcome.OK, q);
        }
        if (q.status() == Status.WITHDRAWN) return new Change(Outcome.NOT_PENDING, q);

        var answeredEvent = new LinkedHashMap<String, Object>();
        answeredEvent.put("questionId", questionId);
        answeredEvent.put("answer", a);
        if (q.turnId() != null && !q.turnId().isBlank()) {
            answeredEvent.put("turnId", q.turnId());
        }
        append(accountId, sessionId, SessionEventType.QUESTION_ANSWERED, answeredEvent);
        // 让下一轮模型从正常历史看到回答；问题状态仍由 question_answered 事件表达。
        recorder(accountId, sessionId).messageStrict("user", "[用户回答] " + a,
            java.util.List.of(), "", "", true, q.turnId());
        Question answered = new Question(q.questionId(), q.sessionId(), q.turnId(), q.text(),
            q.options(), Status.ANSWERED, a, q.createdAt(), System.currentTimeMillis());
        return new Change(Outcome.OK, answered);
    }

    /** 撤回一个仍待答的问题；重复撤回幂等。 */
    public synchronized Change withdraw(String accountId, String sessionId, String questionId) {
        var found = find(accountId, sessionId, questionId);
        if (found.isEmpty()) return new Change(Outcome.NOT_FOUND, null);
        Question q = found.get();
        if (q.status() == Status.ANSWERED) return new Change(Outcome.CONFLICT, q);
        if (q.status() == Status.WITHDRAWN) return new Change(Outcome.OK, q);
        append(accountId, sessionId, SessionEventType.QUESTION_WITHDRAWN,
            Map.of("questionId", questionId));
        Question withdrawn = new Question(q.questionId(), q.sessionId(), q.turnId(), q.text(),
            q.options(), Status.WITHDRAWN, "", q.createdAt(), q.answeredAt());
        return new Change(Outcome.OK, withdrawn);
    }

    private Map<String, Question> fold(String accountId, String sessionId) {
        var out = new LinkedHashMap<String, Question>();
        for (var e : store.visibleEvents(accountId, sessionId)) {
            if (e == null || e.data() == null) continue;
            var d = e.data();
            String type = e.type();
            if (SessionEventType.QUESTION_REQUESTED.type().equals(type)) {
                String id = str(d.get("questionId"));
                if (id.isBlank()) continue;
                out.putIfAbsent(id, new Question(id, sessionId, str(d.get("turnId")),
                    str(d.get("text")), options(d.get("options")), Status.PENDING,
                    "", e.at(), 0));
                continue;
            }
            String id = str(d.get("questionId"));
            if (id.isBlank()) continue;
            Question prev = out.get(id);
            if (prev == null) continue;
            if (SessionEventType.QUESTION_ANSWERED.type().equals(type)
                && prev.status() == Status.PENDING) {
                out.put(id, new Question(prev.questionId(), prev.sessionId(), prev.turnId(),
                    prev.text(), prev.options(), Status.ANSWERED, str(d.get("answer")),
                    prev.createdAt(), e.at()));
            } else if (SessionEventType.QUESTION_WITHDRAWN.type().equals(type)
                && prev.status() == Status.PENDING) {
                out.put(id, new Question(prev.questionId(), prev.sessionId(), prev.turnId(),
                    prev.text(), prev.options(), Status.WITHDRAWN, "",
                    prev.createdAt(), prev.answeredAt()));
            }
        }
        return out;
    }

    private boolean hasAnswerMessage(String accountId, String sessionId, String turnId,
                                     String answer) {
        String expected = "[用户回答] " + answer;
        for (var e : store.visibleEvents(accountId, sessionId)) {
            if (e == null || e.data() == null) continue;
            if (!"message".equals(e.type())) continue;
            var d = e.data();
            if (!"user".equals(str(d.get("role")))) continue;
            if (!expected.equals(str(d.get("text")))) continue;
            if (turnId != null && !turnId.isBlank()) {
                String eventTurn = str(d.get("turnId"));
                if (!turnId.equals(eventTurn)) continue;
            }
            return true;
        }
        return false;
    }

    private void append(String accountId, String sessionId, SessionEventType type,
                        Map<String, Object> data) {
        // 状态变更必须落盘成功才能返回 OK；不能经 progress() 的吞异常降级。
        store.appendNext(accountId, sessionId,
            s -> new EventProtocol.Envelope(EventProtocol.VERSION, s, type.type(),
                System.currentTimeMillis(), data),
            e -> { if (hub != null) hub.publish(accountId, sessionId, e); });
    }

    private SessionRecorder recorder(String accountId, String sessionId) {
        return new SessionRecorder(store, accountId, sessionId,
            e -> { if (hub != null) hub.publish(accountId, sessionId, e); });
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static List<String> options(Object raw) {
        if (!(raw instanceof List<?> list)) return List.of();
        var out = new ArrayList<String>();
        for (Object o : list) {
            if (out.size() >= MAX_OPTIONS) break;
            String s = str(o).strip();
            if (!s.isBlank()) out.add(s.length() <= MAX_OPTION_CHARS
                ? s : s.substring(0, MAX_OPTION_CHARS));
        }
        return List.copyOf(out);
    }
}
