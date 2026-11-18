package com.jujin.agent.cli;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 抽屉面板：JSON → 定宽表格。
 *
 * <p>重点测两个"静默错"：<b>时间字段是 ISO 字符串</b>（用数字解析会显示"未排期"）、
 * <b>空数据要给下一步</b>（不是空白表格）。
 */
class TuiPanelsTest {

    /** 真实响应形状：nextFireAt/lastFiredAt 是 ISO 字符串。 */
    @Test
    void scheduleNextFireIsIsoString() {
        String json = """
            {"schedules":[{"id":"sch-1","name":"盘后简报","cron":"30 15 * * 1-5","paused":false,
              "nextFireAt":"2026-11-09T07:29:59.999Z","lastFiredAt":null,
              "lastStatus":null,"lastError":null}]}""";
        var lines = TuiPanels.schedules(json);
        assertEquals(2, lines.size(), lines.toString());
        assertTrue(lines.get(0).contains("下次触发"), lines.get(0));
        assertFalse(lines.get(1).contains("未排期"), "ISO 时间必须被解析，不能显示未排期: " + lines.get(1));
        assertTrue(lines.get(1).contains("11-09"), lines.get(1));
        assertTrue(lines.get(1).contains("从未运行"), lines.get(1));
    }

    /** 失败要把原因带出来（否则用户只看到"失败"两个字）。 */
    @Test
    void scheduleFailureShowsReason() {
        var lines = TuiPanels.schedules("""
            {"schedules":[{"id":"s","name":"x","cron":"0 9 * * *","lastStatus":"failed",
              "lastError":"LLM 超时","lastFiredAt":"2026-11-06T01:00:00Z","nextFireAt":"2026-11-07T01:00:00Z"}]}""");
        assertTrue(lines.get(1).contains("失败"), lines.get(1));
        assertTrue(lines.get(1).contains("LLM 超时"), lines.get(1));
    }

    /** 空列表要告诉用户"怎么建"，而不是一行表头。 */
    @Test
    void emptySchedulesGivesNextStep() {
        var lines = TuiPanels.schedules("{\"schedules\":[]}");
        assertEquals(1, lines.size());
        assertTrue(lines.get(0).contains("还没有定时任务"), lines.get(0));
        assertTrue(lines.get(0).contains("每天早上"), "要给出怎么建的提示: " + lines.get(0));
    }

    /** `/sessions`：当前会话、归档、队列和待确认标记都要可见。 */
    @Test
    void sessionsMarksCurrentAndOperationalStates() {
        var json = """
            {"sessions":[
              {"id":"main","updatedAt":"2026-11-17T10:00:00Z","turnState":"IDLE",
               "visible":true,"live":false,"queued":0,"queuePaused":false,"awaitingMs":-1,"stalled":false},
              {"id":"old","updatedAt":"2026-11-16T10:00:00Z","turnState":"AWAITING_USER",
               "visible":false,"live":true,"queued":2,"queuePaused":true,
               "awaitingMs":120000,"stalled":true}]}""";
        var lines = TuiPanels.sessions(json, "main");
        assertEquals(3, lines.size(), lines.toString());
        assertTrue(lines.get(1).startsWith("* main"), lines.get(1));
        assertTrue(lines.get(2).contains("old"), lines.get(2));
        assertTrue(lines.get(2).contains("归档"), lines.get(2));
        assertTrue(lines.get(2).contains("队列 2"), lines.get(2));
        assertTrue(lines.get(2).contains("待确认"), lines.get(2));
    }

    /** 本地新会话尚未落盘时，/sessions 也要把它标出来，避免用户以为列表丢了。 */
    @Test
    void sessionsShowsUnsavedCurrentSession() {
        var lines = TuiPanels.sessions("{\"sessions\":[]}", "tui-new");
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("* tui-new")), lines.toString());
    }

    /** `/status`：把运行、审批、队列和接收能力放在一眼能读的几行里。 */
    @Test
    void sessionStatusShowsApprovalQueueAndAdmission() {
        var lines = TuiPanels.sessionStatus("""
            {"sessionId":"s1","turnState":"AWAITING_USER","live":true,"running":true,
             "awaitingApproval":true,"questionCount":2,"queued":1,"inflight":1,
             "steerPending":0,"queuePaused":false,"queueFull":false,
             "canAccept":false,"admission":"blocked"}""");
        String all = String.join("\n", lines);
        assertTrue(all.contains("AWAITING_USER"), all);
        assertTrue(all.contains("待审批 是"), all);
        assertTrue(all.contains("待答问题 2"), all);
        assertTrue(all.contains("队列 1"), all);
        assertTrue(all.contains("可接收 否（blocked）"), all);
        assertTrue(all.contains("/approvals 查看并直接决策"), all);
        assertTrue(all.contains("/questions 查看并回答"), all);
        assertTrue(all.contains("/continue 恢复并订阅"), all);
    }

    /** 回测取消不能被显示成"未在运行"或失败。 */
    @Test
    void backtestProgressShowsCancelled() {
        assertEquals("⏹ 回测已取消", TuiPanels.backtestProgress("""
            {"running":false,"state":"CANCELLED","totalDays":20}"""));
        assertTrue(TuiPanels.backtestProgress("""
            {"running":false,"state":"FAILED","error":"数据不足"}""")
            .contains("数据不足"));
    }

    /** `/history`：turnId 必须完整可见，最近回退点要标在对应 turn 上。 */
    @Test
    void historyShowsTurnIdsAndRewindPoint() {
        var json = """
            {"sessions":[{"sessionId":"main","updatedAt":"2026-11-17T10:00:00Z",
              "turnState":"IDLE","visible":true,"messageCount":4,"rawMessageCount":6,"hiddenTurns":1,
              "hiddenMessageCount":2,"rewoundThroughTurnId":"t_abc123",
              "rewoundAt":"2026-11-17T09:30:00Z","messages":[
                {"role":"user","content":"第一问","turnId":"t_abc123","at":"2026-11-17T09:00:00Z"},
                {"role":"assistant","content":"第一答","turnId":"t_abc123","at":"2026-11-17T09:01:00Z"},
                {"role":"user","content":"第二问","turnId":"t_def456","at":"2026-11-17T09:02:00Z"},
                {"role":"assistant","content":"第二答","turnId":"t_def456","at":"2026-11-17T09:03:00Z"}]}]}""";
        var lines = TuiPanels.history(json, "main");
        String all = String.join("\n", lines);
        assertTrue(all.contains("turn t_abc123  ↩ 回退点"), all);
        assertTrue(all.contains("turn t_def456"), all);
        assertTrue(all.contains("你  第一问"), all);
        assertTrue(all.contains("助手  第一答"), all);
        assertTrue(all.contains("隐藏 1 轮 / 2 条"), all);
        assertTrue(all.contains("t_abc123") && all.contains("t_def456"), all);
    }

    /** 定时任务列表必须带 id，否则用户无法对某条任务执行 /sched resume。 */
    @Test
    void scheduleListShowsIdAndPausedState() {
        var lines = TuiPanels.schedules("""
            {"schedules":[{"id":"sch-1","name":"盘后简报","cron":"30 15 * * 1-5",
              "paused":true,"autoDisabled":true,"nextFireAt":null,"lastStatus":"failed"}]}""");
        assertTrue(lines.get(0).contains("id"), lines.get(0));
        assertTrue(lines.get(1).contains("sch-1"), lines.get(1));
        assertTrue(lines.get(1).contains("自动停用"), lines.get(1));
    }

    /** `/approvals`：批次、工具、决策和 callId 必须可见；空批次明确说没有。 */
    @Test
    void approvalsShowPendingBatch() {
        var json = """
            {"sessionId":"s1","pending":true,
             "approval":{"approvalId":"a1","status":"awaiting","calls":[
               {"callId":"c1","tool":"save_report","decision":"ASK"},
               {"callId":"c2","tool":"schedule_create","decision":"ASK"}]}}""";
        var lines = TuiPanels.approvals(json, "s1");
        assertTrue(lines.get(0).contains("a1"), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.contains("save_report") && l.contains("c1")), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.contains("schedule_create")), lines.toString());

        assertEquals("✓ 当前没有待审批", TuiPanels.approvals(
            "{\"sessionId\":\"s1\",\"pending\":false}", "s1").get(0));
    }

    /** `/questions`：问题 id、状态、正文和选项都要能看到。 */
    @Test
    void questionsShowPendingOptions() {
        var json = """
            {"sessionId":"s1","questions":[
              {"questionId":"q1","text":"按哪种口径？","status":"pending",
               "options":["估值","情绪"]}]}""";
        var lines = TuiPanels.questions(json, "s1");
        assertTrue(lines.get(0).contains("s1"), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.contains("q1") && l.contains("按哪种口径")), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.contains("1) 估值") && l.contains("2) 情绪")), lines.toString());
        assertEquals("✓ 当前没有待答问题", TuiPanels.questions(
            "{\"questions\":[]}", "s1").get(0));
    }

    /** `/run`：状态、步骤、耗时、摘要与取消入口都要可见。 */
    @Test
    void runShowsStatusAndCancelHint() {
        var lines = TuiPanels.run("""
            {"runId":"r1","title":"深度诊断 600519","status":"RUNNING",
             "currentStep":"risk_debate","stepsDone":7,"elapsedMs":12500,
             "summary":null,"error":null,"terminal":false}""");
        String all = String.join("\n", lines);
        assertTrue(all.contains("r1"), all);
        assertTrue(all.contains("执行中"), all);
        assertTrue(all.contains("7 步"), all);
        assertTrue(all.contains("12.5s"), all);
        assertTrue(all.contains("/run-cancel r1"), all);

        var failed = TuiPanels.run("""
            {"runId":"r2","status":"FAILED","terminal":true,
             "error":"数据不足","summary":null}""");
        assertTrue(String.join("\n", failed).contains("失败"), failed.toString());
        assertTrue(String.join("\n", failed).contains("数据不足"), failed.toString());
    }

    /** `/watch`：待复核、今日次数、最近事件和复核结果。 */
    @Test
    void watchShowsPendingAndRecentEvents() {
        var lines = TuiPanels.watch("""
            {"pending":2,"running":false,"reviewsToday":3,"maxReviewsPerDay":20,
             "lastReviewAt":"2026-11-17T10:00:00Z",
             "events":[{"kind":"PRICE","code":"600519","name":"贵州茅台",
               "summary":"价格预警","observedAt":"2026-11-17T09:59:00Z"}],
             "reviews":[{"ok":true,"text":"建议观察","reviewedAt":"2026-11-17T10:00:00Z"}]}""");
        String all = String.join("\n", lines);
        assertTrue(all.contains("待复核 2"), all);
        assertTrue(all.contains("今日 3/20"), all);
        assertTrue(all.contains("价格"), all);
        assertTrue(all.contains("贵州茅台"), all);
        assertTrue(all.contains("建议观察"), all);
    }

    /** `/sched runs`：时间、成功/失败和结果摘要。 */
    @Test
    void scheduleRunsShowHistory() {
        var lines = TuiPanels.scheduleRuns("""
            {"scheduleId":"sch-1","runs":[
              {"id":"r1","ok":true,"firedAt":"2026-11-17T09:00:00Z","result":"简报已生成","error":""},
              {"id":"r2","ok":false,"firedAt":"2026-11-16T09:00:00Z","result":"","error":"LLM 超时"}]}""");
        String all = String.join("\n", lines);
        assertTrue(all.contains("sch-1"), all);
        assertTrue(all.contains("简报已生成"), all);
        assertTrue(all.contains("LLM 超时"), all);
        assertTrue(all.contains("✓"), all);
        assertTrue(all.contains("✗"), all);
    }

    @Test
    void channelsMarksThrottlingAndBlocking() {
        var lines = TuiPanels.channels("""
            {"observed":[
              {"host":"ifzq.gtimg.cn","ratePerSecond":12.0,"requests":100,"status429":0,"status403":0,"avgMillis":139},
              {"host":"free-api.tickflow.org","ratePerSecond":2.0,"requests":50,"status429":30,"status403":0,"avgMillis":557},
              {"host":"bad.example","ratePerSecond":-1.0,"requests":5,"status429":0,"status403":1,"avgMillis":10}]}""");
        assertEquals(4, lines.size());
        assertTrue(lines.get(1).contains("ifzq.gtimg.cn"), lines.get(1));
        assertFalse(lines.get(1).contains("⚠"), "没限流就不该有告警");
        assertTrue(lines.get(2).contains("⚠限流"), lines.get(2));
        assertTrue(lines.get(3).contains("⚠风控"), "403 比 429 严重: " + lines.get(3));
        assertTrue(lines.get(3).contains("未配"), "rate=-1 要显示未配规则: " + lines.get(3));
    }

    /** 回测失败的原因编码在 date 字段里（`ERROR: ...`）—— 不显示等于让用户猜。 */
    @Test
    void backtestFailureCarriesReason() {
        String line = TuiPanels.backtestProgress(
            "{\"running\":false,\"strategyId\":\"\",\"currentDay\":0,\"totalDays\":0,\"date\":\"ERROR: 缺少 2024-01-02 的预计算市场上下文数据。\"}");
        assertTrue(line.contains("回测失败"), line);
        assertTrue(line.contains("预计算"), line);
    }

    @Test
    void backtestProgressShowsRatio() {
        String line = TuiPanels.backtestProgress(
            "{\"running\":true,\"strategyId\":\"momentum\",\"currentDay\":320,\"totalDays\":480,\"date\":\"2025-06-12\"}");
        assertTrue(line.contains("320/480"), line);
        assertTrue(line.contains("66%"), line);
    }

    /** byModel 的值是数字 —— 用 getObject 会抛异常（实测踩到）。 */
    @Test
    void llmHandlesNumericByModel() {
        var lines = TuiPanels.llm("""
            {"requests":7,"promptTokens":14406,"completionTokens":5245,
             "cacheHitTokens":4864,"cacheMissTokens":9542,"cacheHitRate":0.3376,
             "avgFirstTokenMs":-1.0,"byModel":{"deepseek-v4-flash":7}}""");
        assertTrue(lines.stream().anyMatch(l -> l.contains("7 次")), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.contains("33.8%")), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.contains("deepseek-v4-flash → 7")), lines.toString());
    }

    @Test
    void nullJsonDoesNotThrow() {
        assertEquals(1, TuiPanels.schedules(null).size());
        assertEquals(1, TuiPanels.channels(null).size());
        assertEquals(1, TuiPanels.schedules("not json").size());
    }
    /** 没有可用样本：只说"暂无可统计"，不能出现 0% 胜率。 */
    @Test
    void accuracyReportEmptySaysNotZeroPercent() {
        var lines = TuiPanels.accuracyReport("""
            {"account":"local","totalRows":0,"excludedRows":35,"directionalTotal":0,
             "unknownConfidenceRows":0,"qualityCounts":{"UNKNOWN":35},
             "byStrategy":[],"byHorizon":[],"calibration":[],
             "notes":["没有任何已回填的可用决策。"]}""",
            """
            {"count":35,"pending":[{"dueDate":"2027-05-02","ticker":"600519",
             "strategy":"value","decision":"HOLD","quality":"UNKNOWN","daysUntilDue":169}]}""");
        String all = String.join("\n", lines);
        assertTrue(all.contains("暂无可统计样本"), all);
        assertTrue(all.contains("UNKNOWN 35"), all);
        assertTrue(all.contains("待回填：35 条"), all);
        assertTrue(all.contains("2027-05-02"), all);
        assertFalse(all.contains("0.0%"), "没有可用样本时不能打印 0%: " + all);
    }

    /** 有数据时：方向/超额/置信度分开，-1/null 显示 —，样本不足明确标注。 */
    @Test
    void accuracyReportFormatsRatesAndUnknownConfidence() {
        var lines = TuiPanels.accuracyReport("""
            {"account":"local","totalRows":2,"excludedRows":1,"directionalTotal":2,
             "unknownConfidenceRows":1,"qualityCounts":{"OK":2,"FAILED":1},
             "byStrategy":[{"key":"value","samples":2,"directionHitRate":0.5,
               "excessHitRate":-1,"avgConfidence":null,"sufficient":false}],
             "byHorizon":[],
             "calibration":[{"band":"80-90","samples":2,"claimedAvgPercent":85.0,
               "actualHitRate":0.0,"sufficient":true}],
             "notes":[]}""", null);
        String all = String.join("\n", lines);
        assertTrue(all.contains("50.0%"), all);
        assertTrue(all.contains("—"), "缺失比率要显示破折号: " + all);
        assertTrue(all.contains("不足"), all);
        assertTrue(all.contains("85.0%"), all);
        assertTrue(all.contains("待回填：（/api/ledger/pending 不可用）"), all);
    }

    /** 坏 JSON 不能把 TUI 命令打崩。 */
    @Test
    void accuracyReportBadJsonIsReadable() {
        var lines = TuiPanels.accuracyReport("not json", null);
        assertEquals(1, lines.size());
        assertTrue(lines.get(0).contains("解析失败"), lines.get(0));
        assertEquals(1, TuiPanels.accuracyReport(null, null).size());
    }

    /** 命令结果：成功摘要与失败原因都要是人话，不打印整份 JSON。 */
    @Test
    void commandResultSummarizesBackfill() {
        var lines = TuiPanels.commandResult("""
            {"command":"ledger_backfill","status":"OK",
             "message":"回填完成：扫描 35 条，回填 0 条，未到期 35 条，无数据 0 条。",
             "data":{"scanned":35,"filled":0,"skippedNotMature":35,"skippedNoData":0}}""");
        String all = String.join("\n", lines);
        assertTrue(all.contains("✓ 回填完成"), all);
        assertTrue(all.contains("回填 0"), all);
        assertTrue(all.contains("未到期 35"), all);
    }

    @Test
    void commandResultShowsError() {
        var lines = TuiPanels.commandResult(
            "{\"status\":\"FAILED\",\"message\":\"命令执行失败：数据库忙\"}");
        assertEquals(1, lines.size());
        assertTrue(lines.get(0).startsWith("✗ "), lines.get(0));
        assertTrue(lines.get(0).contains("数据库忙"), lines.get(0));
    }

    @Test
    void commandResultShowsCalibrationRows() {
        var lines = TuiPanels.commandResult("""
            {"command":"refresh_calibration","status":"OK",
             "message":"校准已刷新：1 个区间，样本 3 条。",
             "data":{"calibration":[{"band":"80-90","samples":3,
               "claimedAvgPercent":85.0,"actualHitRate":0.3333}]}}""");
        String all = String.join("\n", lines);
        assertTrue(all.contains("80-90"), all);
        assertTrue(all.contains("85.0%"), all);
        assertTrue(all.contains("33.3%"), all);
    }

    @Test
    void accuracyReportLabelsBacktestAndSkipsPending() {
        var lines = TuiPanels.accuracyReport("""
            {"account":"local","source":"backtest","totalRows":0,"excludedRows":0,
             "directionalTotal":0,"unknownConfidenceRows":0,"qualityCounts":{},
             "byStrategy":[],"byHorizon":[],"calibration":[],"notes":[]}""", null);
        String all = String.join("\n", lines);
        assertTrue(all.contains("回测样本"), all);
        assertTrue(all.contains("待回填：回测样本不适用"), all);
        assertFalse(all.contains("/api/ledger/pending 不可用"), all);
    }

    @Test
    void auditTableShowsOriginStatusAndPagingHint() {
        var lines = TuiPanels.audit("""
            {"total":2,"limit":1,"offset":0,"count":1,"hasMore":true,
             "audit":[{"command":"export_accuracy_report","origin":"TUI",
               "status":"OK","message":"报告已生成","createdAt":"2026-11-13T11:00:00Z"}]}""");
        String all = String.join("\n", lines);
        assertTrue(all.contains("共 2 条"), all);
        assertTrue(all.contains("TUI"), all);
        assertTrue(all.contains("export_accuracy_report"), all);
        assertTrue(all.contains("OK"), all);
        assertTrue(all.contains("还有更多"), all);
    }

}
