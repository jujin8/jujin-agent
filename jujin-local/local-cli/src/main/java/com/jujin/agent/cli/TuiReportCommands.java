package com.jujin.agent.cli;

import com.jujin.freeway.commons.json.JsonUtils;
import org.jline.reader.LineReader;
import org.jline.terminal.Terminal;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * TUI 的诊断 / 回测 / 用量类命令 —— 从 {@link TuiMain} 抽出。
 *
 * <p>这一组命令的共同点：都是"发请求 → 轮询或读流 → 用 {@link TuiPanels} 排版"，
 * 不碰会话状态机。抽出来之后 TuiMain 只保留命令分发与对话主循环，
 * 这些命令的 HTTP 细节可以被单独审视（尤其 /bt 的"见到 running 之前不判结束"竞态注释）。
 */
final class TuiReportCommands {

    private final TuiMain owner;

    TuiReportCommands(TuiMain owner) {
        this.owner = owner;
    }


    /**
     * `/diag`：订阅诊断 SSE，边跑边打节点行，结尾给汇总。
     *
     * <p>节点 `start` 不占屏（只记时间），`done` 打一行带耗时 —— 40 节点平铺会淹掉结论。
     */
    void diagnose(String args, Terminal t) {
        // 默认 light：21 节点跳过辩论（full 要 30 节点、5~10 分钟、多次 LLM）。
        // 想看完整辩论必须显式要 —— 默认值应该是"便宜的那个"。
        String[] a = args.isBlank() ? new String[0] : args.split("\\s+");
        String code = a.length > 0 ? a[0] : "";
        String mode = a.length > 1 ? a[1].strip().toLowerCase(java.util.Locale.ROOT) : "light";
        if (!"light".equals(mode) && !"full".equals(mode) && !"agent".equals(mode)) {
            mode = "light";
        }
        if (code.isBlank()) {
            t.writer().println("用法：/diag 600519 [light|full|agent]（默认 light）");
            t.writer().flush();
            return;
        }
        var diag = new TuiDiagnosis();
        boolean tty = Tty.isInteractive();
        t.writer().println("⏺ 诊断 " + code + "（" + mode + "）…");
        t.writer().flush();
        try {
            sse("/api/analysis/" + code + "/stream?mode=" + mode, data -> {
                try {
                    var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(data);
                    String node = o.getString("node");
                    String status = o.getString("status");
                    if (node != null && "result".equals(status)) {
                        // 结论文在 **extra** 里（实测：顶层没有 decision）
                        var extra = o.getObject("extra");
                        if (extra != null) {
                            String d = extra.getString("decision");
                            Integer c = extra.getInt("confidence");
                            Integer cal = extra.getInt("calibratedConfidence");
                            Boolean applied = extra.getBoolean("calibrationApplied");
                            Integer samples = extra.getInt("calibrationSamples");
                            Double pos = extra.getDouble("position");
                            diag.onResult(d, c == null ? -1 : c,
                                cal == null && c != null ? c : (cal == null ? -1 : cal),
                                Boolean.TRUE.equals(applied),
                                samples == null ? 0 : samples,
                                pos == null ? -1 : pos);
                        }
                        return;
                    }
                    if (node != null) {
                        Integer prog = o.getInt("progress");
                        for (String line : diag.onEvent(node, status, o.getString("label"),
                                prog == null ? 0 : prog, System.currentTimeMillis())) {
                            t.writer().println(line);
                        }
                        if (tty) {
                            String live = diag.liveLine();
                            if (live != null) {
                                t.writer().print("\r\u001b[2K" + live);
                            }
                        }
                        t.writer().flush();
                    }
                } catch (RuntimeException ignored) { }
            });
        } catch (Exception e) {
            t.writer().println("\n✗ 诊断中断：" + (e.getMessage() == null
                ? e.getClass().getSimpleName() : e.getMessage()));
        }
        for (String line : diag.tree()) t.writer().println(line);
        t.writer().flush();
    }

    /** `/bt [策略] [起] [止]`：提交回测 → 轮询进度 → 打结果摘要。 */
    void backtest(String args, Terminal t) {
        String[] a = args.isBlank() ? new String[0] : args.split("\\s+");
        if (a.length > 0 && "cancel".equalsIgnoreCase(a[0])) {
            cancelBacktest(t, a.length > 1 ? a[1] : "");
            return;
        }
        String strategy = a.length > 0 ? a[0] : "momentum";
        String start = a.length > 1 ? a[1] : "2024-01-01";
        String end = a.length > 2 ? a[2] : java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).toString();
        try {
            var req = owner.request("/api/backtest/run?strategy="
                    + strategy + "&start=" + start + "&end=" + end)
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            var resp = owner.http.send(req, HttpResponse.BodyHandlers.ofString());
            String runId = owner.firstMatch(resp.body(), "\"runId\"\\s*:\\s*\"([^\"]+)\"");
            if (runId == null) {
                t.writer().println("✗ 提交失败：HTTP " + resp.statusCode() + " " + resp.body());
                t.writer().flush();
                return;
            }
            t.writer().println("⏺ 回测 " + strategy + " " + start + "→" + end + "（runId=" + runId + "）");
            t.writer().flush();
            long deadline = System.currentTimeMillis() + 15 * 60 * 1000;
            String last = "";
            boolean sawRunning = false;
            boolean failed = false;
            int idleTicks = 0;
            while (System.currentTimeMillis() < deadline) {
                String json = owner.get("/api/backtest/progress?runId=" + runId);
                String line = TuiPanels.backtestProgress(json);
                if (!line.equals(last)) {
                    t.writer().println(line);
                    t.writer().flush();
                    last = line;
                }
                boolean running = json != null && json.contains("\"running\":true");
                if (line.contains("回测失败")) {
                    failed = true;
                    break;                  // 失败就立刻收口，不必再等 10 秒
                }
                if (running) {
                    sawRunning = true;
                    idleTicks = 0;
                } else {
                    idleTicks++;
                    // 竞态：刚提交时引擎还没把 running 置 true。
                    // 判据 =「见过 running 之后又停了」或「连续 5 次（约 10s）都没起来」
                    if (sawRunning || idleTicks >= 5) break;
                }
                Thread.sleep(2000);
            }
            if (!sawRunning) {
                t.writer().println("（回测未启动或极快完成 —— 直接看结果）");
                t.writer().flush();
            }
            if (failed) {
                t.writer().flush();
                return;                      // 失败原因已经打印过
            }
            // 结果落盘可能比进度结束晚一点：给几秒重试，别立刻说"取不到"
            String result = null;
            for (int i = 0; i < 10 && result == null; i++) {
                result = owner.get("/api/backtest/results/" + runId);
                if (result == null) Thread.sleep(1000);
            }
            t.writer().println(result == null
                ? "（结果未持久化；若原因是缺预计算数据，先跑 POST /api/precompute/factor）"
                : summarizeBacktest(result));
        } catch (Exception e) {
            t.writer().println("✗ 回测失败：" + (e.getMessage() == null
                ? e.getClass().getSimpleName() : e.getMessage()));
        }
        t.writer().flush();
    }

    void cancelBacktest(Terminal t, String runId) {
        if (runId == null || runId.isBlank()) {
            t.writer().println("用法：/bt cancel <runId>（runId 在 /bt 提交时显示）");
            t.writer().flush();
            return;
        }
        try {
            var req = owner.request("/api/backtest/cancel?runId=" + owner.encode(runId))
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            var resp = owner.http.send(req, HttpResponse.BodyHandlers.ofString());
            String body = resp.body() == null ? "" : resp.body();
            if (resp.statusCode() / 100 == 2) {
                t.writer().println("⏹ 已提交取消 " + runId + "；回测会在下一个交易日边界停下");
            } else if (resp.statusCode() == 409) {
                t.writer().println("! 回测已结束，无法取消");
            } else {
                t.writer().println("✗ 取消失败：HTTP " + resp.statusCode() + " " + owner.oneLine(body));
            }
        } catch (Exception e) {
            t.writer().println("✗ 取消失败：" + e.getMessage());
        }
        t.writer().flush();
    }

    /** 回测结果摘要：只取几个能判断好坏的数（不打印整份 JSON）。 */
    private String summarizeBacktest(String json) {
        var sb = new StringBuilder("─ 回测结果：");
        for (String k : new String[]{"totalReturn", "annualReturn", "sharpe", "maxDrawdown", "winRate", "tradeCount"}) {
            String v = owner.firstMatch(json, "\"" + k + "\"\\s*:\\s*([-0-9.eE]+)");
            if (v != null) sb.append(' ').append(k).append('=').append(v);
        }
        return sb.length() > 7 ? sb.toString() : "─ 回测完成（结果字段未识别）";
    }

    /** `/report`：准确率报告；与 Web `/reports` 共用同一份 API 与口径。 */
    void printAccuracy(Terminal t, String sourceArg) {
        String source = sourceArg == null || sourceArg.isBlank() ? "diagnosis" : sourceArg;
        if (!"diagnosis".equals(source) && !"backtest".equals(source)) {
            t.writer().println("用法：/report [diagnosis|backtest]（默认 diagnosis）");
            t.writer().flush();
            return;
        }
        // 用 TUI 的 --account 选择本地账户；不带 header 会回到当前 local 账户。
        String stats = owner.getForAccount("/api/ledger/stats?source=" + source);
        String pending = "diagnosis".equals(source)
            ? owner.getForAccount("/api/ledger/pending") : null;
        for (String line : TuiPanels.accuracyReport(stats, pending)) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    /** `/calibrate`：重新计算校准快照（只读，不改账本）。 */
    void runCalibration(Terminal t, String sourceArg) {
        String source = sourceArg == null || sourceArg.isBlank() ? "diagnosis" : sourceArg;
        if (!"diagnosis".equals(source) && !"backtest".equals(source)) {
            t.writer().println("用法：/calibrate [diagnosis|backtest]（默认 diagnosis）");
            t.writer().flush();
            return;
        }
        String json = owner.postJsonForAccount("/api/commands/refresh_calibration",
            "{\"source\":\"" + source + "\"}");
        for (String line : TuiPanels.commandResult(json)) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    /** `/export`：生成与 Web 相同的报告并写到当前目录。 */
    void exportAccuracyReport(Terminal t, String sourceArg) {
        String source = sourceArg == null || sourceArg.isBlank() ? "diagnosis" : sourceArg;
        if (!"diagnosis".equals(source) && !"backtest".equals(source)) {
            t.writer().println("用法：/export [diagnosis|backtest]（默认 diagnosis）");
            t.writer().flush();
            return;
        }
        String json = owner.postJsonForAccount("/api/commands/export_accuracy_report",
            "{\"source\":\"" + source + "\"}");
        try {
            var r = com.jujin.freeway.commons.json.JsonUtils.parseObject(json);
            if (!"OK".equals(r.getString("status"))) {
                for (String line : TuiPanels.commandResult(json)) t.writer().println(line);
                t.writer().flush();
                return;
            }
            var data = r.getObject("data");
            String content = data == null ? null : data.getString("content");
            String rawName = data == null ? null : data.getString("filename");
            if (content == null || content.isBlank()) {
                t.writer().println("✗ 报告正文为空，未写文件");
                t.writer().flush();
                return;
            }
            String name = rawName == null || rawName.isBlank()
                ? "accuracy-report.md" : Path.of(rawName).getFileName().toString();
            Path out = Path.of(name).toAbsolutePath();
            Files.writeString(out, content, java.nio.charset.StandardCharsets.UTF_8);
            t.writer().println("✓ 报告已导出：" + out + "（" + content.length() + " 字符）");
        } catch (Exception e) {
            t.writer().println("✗ 导出失败：" + (e.getMessage() == null
                ? e.getClass().getSimpleName() : e.getMessage()));
        }
        t.writer().flush();
    }

    /** `/backfill`：显式确认后才发 confirm=true，避免误触回填。 */
    void runBackfill(Terminal t, LineReader reader) {
        runBackfill(t, prompt -> owner.askYesNo(reader, prompt));
    }

    void runBackfill(Terminal t, java.util.function.Predicate<String> confirm) {
        t.writer().println("将回填所有已到期、尚未判责的决策；这会写入账本。");
        t.writer().flush();
        if (!confirm.test("确认回填？[y/N]：")) {
            t.writer().println("已取消，未回填");
            t.writer().flush();
            return;
        }
        String json = owner.postJsonForAccount("/api/commands/ledger_backfill",
            "{\"confirm\":true}");
        for (String line : TuiPanels.commandResult(json)) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    /** `/audit [WEB|TUI|AGENT] [status] [limit] [offset]`：命令审计，服务端过滤/翻页。 */
    void printAudit(Terminal t, String args) {
        String origin = null, status = null;
        int limit = 20, offset = 0;
        if (args != null && !args.isBlank()) {
            String[] a = args.strip().split("\\s+");
            if (a.length > 0) origin = a[0].toUpperCase(java.util.Locale.ROOT);
            if (a.length > 1) status = a[1].toUpperCase(java.util.Locale.ROOT);
            try {
                if (a.length > 2 && !a[2].isBlank()) limit = Integer.parseInt(a[2]);
                if (a.length > 3 && !a[3].isBlank()) offset = Integer.parseInt(a[3]);
            } catch (NumberFormatException e) {
                t.writer().println("用法：/audit [origin] [status] [limit] [offset]");
                t.writer().flush();
                return;
            }
            limit = Math.max(1, Math.min(200, limit));
            offset = Math.max(0, offset);
        }
        String path = "/api/commands/audit?limit=" + limit + "&offset=" + offset;
        if (origin != null && !origin.isBlank()) path += "&origin=" + owner.encode(origin);
        if (status != null && !status.isBlank()) path += "&status=" + owner.encode(status);
        String json = owner.getForAccount(path);
        for (String line : TuiPanels.audit(json)) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    void printLlm(Terminal t) {
        for (String line : com.jujin.agent.cli.TuiPanels.llm(owner.get("/api/metrics/llm"))) {
            t.writer().println(line);
        }
        t.writer().flush();
    }
    /**
     * 逐行读 SSE（data: {json}），每帧回调一次。
     *
     * <p>放在本类是因为目前只有 /diag 用它；若将来多处需要，再上提到独立客户端。
     */
    void sse(String url, Consumer<String> onData) throws Exception {
        var req = owner.request(url)
            .timeout(Duration.ofMinutes(30)).GET().build();
        var resp = owner.http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() / 100 != 2) {
            String bodyText;
            try (var in = resp.body()) {
                bodyText = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            }
            String why = bodyText.isBlank() ? "" : " " + TuiMain.oneLine(bodyText);
            throw new java.io.IOException("SSE 请求失败：HTTP " + resp.statusCode() + why);
        }
        try (var in = resp.body();
             var br = new java.io.BufferedReader(
                 new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("data:")) onData.accept(line.substring(5).strip());
            }
        }
    }
}
