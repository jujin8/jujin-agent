package com.jujin.agent.cli;

import com.jujin.freeway.commons.json.JsonUtils;
import org.jline.reader.LineReader;
import org.jline.terminal.Terminal;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

/**
 * TUI 的"独立问题"流程 —— 提问、回答、撤回、列表。
 *
 * <p>从 {@link TuiMain} 抽出。与审批的区别在这里被固定下来：问题<b>不阻塞当前轮</b>
 * （继续输入即视为答复），所以这些方法只改服务端问题状态，不碰 turn 状态机。
 * 这也是为什么回答后提示是"发送下一条消息继续"，而不是自动 resume。
 */
final class TuiQuestionController {

    private final TuiMain owner;

    TuiQuestionController(TuiMain owner) {
        this.owner = owner;
    }

    void questionsCommand(Terminal t, String args) {
        String sid = owner.sessionId();
        if (sid == null || sid.isBlank()) {
            t.writer().println("还没有会话（先发一条消息）");
            t.writer().flush();
            return;
        }
        String[] a = args.isBlank() ? new String[0] : args.strip().split("\\s+", 3);
        if (a.length == 0) {
            printQuestions(t, sid);
            return;
        }
        String action = a[0].toLowerCase(java.util.Locale.ROOT);
        if ("answer".equals(action)) {
            if (a.length < 3 || a[1].isBlank()) {
                t.writer().println("用法：/questions answer <questionId> <回答>");
                t.writer().flush();
                return;
            }
            String questionId = a[1];
            String raw = a[2];
            var question = pendingQuestions(sid).stream()
                .filter(q -> questionId.equals(q.questionId())).findFirst().orElse(null);
            if (question == null) {
                t.writer().println("✗ 问题不在待答列表：" + questionId);
                t.writer().flush();
                return;
            }
            String answer = mapQuestionAnswer(raw, question.options());
            if (answerQuestion(t, sid, questionId, answer)) {
                t.writer().println("✓ 回答已记录；需要继续请发送下一条消息");
            }
            t.writer().flush();
            return;
        }
        if ("withdraw".equals(action)) {
            if (a.length < 2 || a[1].isBlank()) {
                t.writer().println("用法：/questions withdraw <questionId>");
                t.writer().flush();
                return;
            }
            if (withdrawQuestion(t, sid, a[1])) {
                t.writer().println("✓ 问题已撤回");
            }
            t.writer().flush();
            return;
        }
        // 兼容 /questions <sessionId> 查看其他会话。
        printQuestions(t, a[0]);
    }

    static String mapQuestionAnswer(String raw, List<String> options) {
        if (options == null || options.isEmpty()) return raw;
        try {
            int index = Integer.parseInt(raw.strip());
            if (index >= 1 && index <= options.size()) return options.get(index - 1);
        } catch (NumberFormatException ignored) {
            // 自由回答
        }
        return raw;
    }

    void printQuestions(Terminal t, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            t.writer().println("还没有会话（先发一条消息，或用 /questions <id>）");
            t.writer().flush();
            return;
        }
        var body = owner.get("/api/sessions/" + owner.encode(sessionId) + "/questions?status=pending");
        for (String line : TuiPanels.questions(body, sessionId)) {
            t.writer().println(line);
        }
        if (body != null && !body.contains("\"questions\":[]")) {
            t.writer().println("  → /questions answer <questionId> <回答> | withdraw <questionId>");
        }
        t.writer().flush();
    }

    void handlePendingQuestions(String sessionId, Terminal t, LineReader reader) {
        var questions = pendingQuestions(sessionId);
        if (questions.isEmpty()) return;
        for (var q : questions) {
            t.writer().println("❓ " + q.text());
            for (int i = 0; i < q.options().size(); i++) {
                t.writer().println("  " + (i + 1) + ") " + q.options().get(i));
            }
            String prompt = q.options().isEmpty()
                ? "回答（Enter 跳过，/withdraw 撤回）："
                : "输入选项编号或自由回答（Enter 跳过，/withdraw 撤回）：";
            String input;
            try {
                input = reader.readLine(prompt);
            } catch (org.jline.reader.EndOfFileException
                     | org.jline.reader.UserInterruptException e) {
                return;
            }
            if (input == null) return;
            String answer = input.strip();
            if (answer.isEmpty()) continue;
            if ("/withdraw".equalsIgnoreCase(answer)) {
                if (withdrawQuestion(t, sessionId, q.questionId())) {
                    t.writer().println("✓ 问题已撤回");
                }
                t.writer().flush();
                continue;
            }
            if (!q.options().isEmpty()) {
                try {
                    int index = Integer.parseInt(answer);
                    if (index >= 1 && index <= q.options().size()) {
                        answer = q.options().get(index - 1);
                    }
                } catch (NumberFormatException ignored) {
                    // 自由回答
                }
            }
            if (answerQuestion(t, sessionId, q.questionId(), answer)) {
                t.writer().println("✓ 回答已记录；发送下一条消息继续。");
            }
            t.writer().flush();
        }
    }

    List<TuiMain.PendingQuestion> pendingQuestions(String sessionId) {
        try {
            var body = owner.get("/api/sessions/" + owner.encode(sessionId) + "/questions?status=pending");
            if (body == null) return List.of();
            var root = JsonUtils.parseObject(body);
            var arr = root == null ? null : root.getArray("questions");
            if (arr == null) return List.of();
            var out = new java.util.ArrayList<TuiMain.PendingQuestion>();
            for (int i = 0; i < arr.size(); i++) {
                var q = arr.getObject(i);
                if (q == null) continue;
                String id = q.getString("questionId");
                if (id == null || id.isBlank()) continue;
                var options = new java.util.ArrayList<String>();
                var oa = q.getArray("options");
                if (oa != null) {
                    for (int j = 0; j < oa.size(); j++) {
                        String option = oa.getString(j);
                        if (option != null && !option.isBlank()) options.add(option);
                    }
                }
                String text = q.getString("text");
                out.add(new TuiMain.PendingQuestion(id, text == null ? "" : text, List.copyOf(options)));
            }
            return out;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    boolean answerQuestion(Terminal t, String sessionId, String questionId, String answer) {
        try {
            var body = "{\"answer\":\"" + owner.esc(answer) + "\",\"continue\":false}";
            var req = owner.request("/api/sessions/" + owner.encode(sessionId)
                    + "/questions/" + owner.encode(questionId) + "/answer")
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var resp = owner.http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 == 2) return true;
            owner.t(t, "✗ 回答失败：HTTP " + resp.statusCode() + " " + owner.oneLine(resp.body()));
            return false;
        } catch (Exception e) {
            owner.t(t, "✗ 回答失败：" + e.getMessage());
            return false;
        }
    }

    boolean withdrawQuestion(Terminal t, String sessionId, String questionId) {
        try {
            var req = owner.request("/api/sessions/" + owner.encode(sessionId)
                    + "/questions/" + owner.encode(questionId) + "/withdraw")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            var resp = owner.http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 == 2) return true;
            owner.t(t, "✗ 撤回失败：HTTP " + resp.statusCode() + " " + owner.oneLine(resp.body()));
            return false;
        } catch (Exception e) {
            owner.t(t, "✗ 撤回失败：" + e.getMessage());
            return false;
        }
    }
}
