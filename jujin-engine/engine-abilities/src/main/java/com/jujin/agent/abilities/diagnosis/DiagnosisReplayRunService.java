package com.jujin.agent.abilities.diagnosis;

import com.jujin.agent.assess.engine.DiagnosisReplayPort;
import com.jujin.agent.assess.engine.DiagnosisReplayService;
import com.jujin.agent.runtime.run.RunCancellations;
import com.jujin.agent.runtime.run.RunHandle;
import com.jujin.agent.runtime.run.RunId;
import com.jujin.agent.runtime.run.RunStatus;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.object.ObjectStoragePort;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * LLM 历史重放的**异步长任务**编排 —— 提交即返回 runId，结果落对象存储。
 *
 * <h2>为什么必须异步</h2>
 * 一次重放 = 股票数 × 交易日 次完整诊断，每次约 27–30 次付费 LLM 调用。
 * 同步 HTTP 请求会挂几小时且无法取消；现在它和 deep_diagnosis 一样是一条 run：
 * 状态/进度/取消走 {@link RunStore}，任意副本都能查、都能取消。
 *
 * <h2>与 quant 组合回测的边界</h2>
 * 这不是组合回测（没有仓位/手续费/滑点），路由也不再共用 {@code /api/backtest}：
 * 只走 {@code /api/diagnosis-replay/*}。
 *
 * <h2>成本预算</h2>
 * 单股交易日上限在 {@link DiagnosisReplayService}；这里再加一道
 * **股票数 × 交易日** 的总预算 {@link #MAX_TOTAL_DIAGNOSES}，提交时先估算
 * （只读 K 线、不调 LLM）再决定是否接受。
 */
public final class DiagnosisReplayRunService {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisReplayRunService.class);

    /** run 的领域标识 —— runtime 不认识它，只是字符串。 */
    public static final String KIND = "diagnosis.replay";

    /** 单次提交最多股票数（与 HTTP 层 {@code AnalysisLimits} 同源；能力层不依赖 web）。 */
    public static final int MAX_CODES = 5;

    /**
     * 总预算：一次提交最多触发多少次完整 LLM 诊断（股票数 × 交易日）。
     * 60 × 约 30 次调用 ≈ 1800 次付费调用；比原来最坏 5 × 30 = 150 次降了 60%。
     */
    public static final int MAX_TOTAL_DIAGNOSES = 60;

    /** 估算用的单次诊断 LLM 调用数（full DAG 约 27 次，取 30 留余量）。 */
    public static final int LLM_CALLS_PER_DIAGNOSIS = 30;

    public static final String RESULT_BUCKET = DiagnosisRunService.RESULT_BUCKET;

    private final DiagnosisReplayPort replay;
    private final RunStore runs;
    private final RunCancellations cancellations;
    /** 结果 JSON：{@code runs/<account>/<runId>-replay.json}；null = 测试/未装配。 */
    private final ObjectStoragePort objects;

    @Inject
    public DiagnosisReplayRunService(DiagnosisReplayPort replay, RunStore runs,
                                     RunCancellations cancellations, ObjectStoragePort objects) {
        this.replay = replay;
        this.runs = runs;
        this.cancellations = cancellations;
        this.objects = objects;
    }

    /** 测试/离线构造：不写结果 JSON（result 走 run.summary）。 */
    public DiagnosisReplayRunService(DiagnosisReplayPort replay, RunStore runs,
                                     RunCancellations cancellations) {
        this(replay, runs, cancellations, null);
    }

    public record Request(Market market, List<String> codes, LocalDate from, LocalDate to) {
        public Request {
            codes = codes == null ? List.of() : List.copyOf(codes);
        }
    }

    /** 提交前的成本估算（只读 K 线）。 */
    public record Estimate(int stocks, int diagnoses, long estimatedLlmCalls) {}

    /** 提交结果：run 句柄 + 当时的估算，HTTP 层直接回给调用方。 */
    public record Submission(RunHandle handle, Estimate estimate) {}

    /** 单只股票的重放汇总。 */
    public record StockReplay(String code, int totalRuns, int wins, int losses,
                              double winRate, double avgReturn,
                              double avgWinReturn, double avgLossReturn,
                              List<DiagnosisReplayService.ReplayResult> results) {}

    /** 最终结果（落对象存储的 JSON 同构）。 */
    public record Outcome(String runId, String market, LocalDate from, LocalDate to,
                          List<StockReplay> stocks, int totalRuns, int wins, int losses,
                          double winRate, double avgReturn, long elapsedMs) {

        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("runId", runId);
            m.put("market", market);
            m.put("from", from.toString());
            m.put("to", to.toString());
            var list = new ArrayList<Map<String, Object>>();
            for (var s : stocks) {
                var sm = new LinkedHashMap<String, Object>();
                sm.put("code", s.code());
                sm.put("totalRuns", s.totalRuns());
                sm.put("wins", s.wins());
                sm.put("losses", s.losses());
                sm.put("winRate", s.winRate());
                sm.put("avgReturn", s.avgReturn());
                sm.put("avgWinReturn", s.avgWinReturn());
                sm.put("avgLossReturn", s.avgLossReturn());
                var rows = new ArrayList<Map<String, Object>>();
                for (var r : s.results()) {
                    var rm = new LinkedHashMap<String, Object>();
                    rm.put("date", r.date().toString());
                    rm.put("decision", r.decision().name());
                    rm.put("confidence", r.confidence());
                    rm.put("position", r.position());
                    if (r.entryPrice() != null) rm.put("entryPrice", r.entryPrice().doubleValue());
                    if (r.exitPrice() != null) rm.put("exitPrice", r.exitPrice().doubleValue());
                    if (r.returnPct() != null) rm.put("returnPct", r.returnPct().doubleValue());
                    rm.put("win", r.win());
                    rows.add(rm);
                }
                sm.put("results", rows);
                list.add(sm);
            }
            m.put("stocks", list);
            m.put("totalRuns", totalRuns);
            m.put("wins", wins);
            m.put("losses", losses);
            m.put("winRate", winRate);
            m.put("avgReturn", avgReturn);
            m.put("elapsedMs", elapsedMs);
            return m;
        }
    }

    /** 只读估算：股票数 × 可重放交易日（不触达 LLM）。 */
    public Estimate estimate(Request req) {
        int diagnoses = 0;
        for (String code : req.codes()) {
            diagnoses += Math.max(0, replay.plannedDays(code, req.market(), req.from(), req.to()));
        }
        return new Estimate(req.codes().size(), diagnoses,
            (long) diagnoses * LLM_CALLS_PER_DIAGNOSIS);
    }

    /**
     * 提交一次重放。**立即返回**（不等结果）。
     *
     * @throws IllegalArgumentException 参数非法或超出总预算（HTTP 层映射 400）
     */
    public Submission submit(String accountId, Request req) {
        validate(req);
        var estimate = estimate(req);
        if (estimate.diagnoses() == 0) {
            throw new IllegalArgumentException("区间内没有可重放的交易日（需要区间内至少 1 个交易日，"
                + "且之后还有 5 根 K 线可算前向收益）");
        }
        if (estimate.diagnoses() > MAX_TOTAL_DIAGNOSES) {
            throw new IllegalArgumentException("本次会触发 " + estimate.diagnoses()
                + " 次完整诊断（" + estimate.stocks() + " 只 × 最多 "
                + DiagnosisReplayService.MAX_REPLAY_DAYS + " 交易日），超过总预算 "
                + MAX_TOTAL_DIAGNOSES + " 次 —— 每次约 " + LLM_CALLS_PER_DIAGNOSIS
                + " 次付费 LLM 调用。请缩短区间或减少股票。");
        }

        var handle = runs.create(KIND, accountId, title(req));
        cancellations.arm(handle.id());
        Thread.ofVirtual().name("replay-" + handle.id().value())
            .start(() -> execute(handle.id(), accountId, req));
        return new Submission(handle, estimate);
    }

    /** 按账户与 kind 查一条重放 run；不存在/不属于当前账户都返回空。 */
    public Optional<RunHandle> find(String accountId, RunId id) {
        return runs.get(id).filter(h -> KIND.equals(h.kind())
            && accountId != null && accountId.equals(h.accountId()));
    }

    /** 取消：先置进程内信号（本副本立即停），再落共享终态（跨副本查询可见）。 */
    public boolean cancel(String accountId, RunId id) {
        if (find(accountId, id).isEmpty()) return false;
        cancellations.cancel(id);
        return runs.cancel(id, "已取消：用户主动停止");
    }

    /** 读取成功 run 的结果 JSON；未成功/未写完/不存在都返回空。 */
    @SuppressWarnings("unchecked")
    public Optional<Map<String, Object>> result(String accountId, RunId id) {
        var handle = find(accountId, id).orElse(null);
        if (handle == null || handle.status() != RunStatus.SUCCEEDED || objects == null) {
            return Optional.empty();
        }
        try {
            return objects.get(RESULT_BUCKET, resultKey(accountId, id))
                .map(bytes -> new String(bytes, StandardCharsets.UTF_8))
                .map(text -> {
                    var o = JsonUtils.parseObject(text);
                    return o == null ? null : (Map<String, Object>) o.toMap();
                });
        } catch (Exception e) {
            LOG.warn("[replay] 读取结果失败 {}：{}", id, e.getMessage());
            return Optional.empty();
        }
    }

    // ── 执行 ────────────────────────────────────────────────

    private void execute(RunId id, String accountId, Request req) {
        long t0 = System.currentTimeMillis();
        try {
            runs.markRunning(id);
            var steps = new AtomicInteger();
            var stocks = new ArrayList<StockReplay>();
            int total = 0, wins = 0, losses = 0;
            double sumReturn = 0;

            for (String code : req.codes()) {
                if (cancelled(id)) break;
                var stats = replay.run(code, req.market(), req.from(), req.to(),
                    new ProgressSink(id, code, steps));
                if (stats.totalRuns() == 0) continue;
                total += stats.totalRuns();
                wins += stats.wins();
                losses += stats.losses();
                sumReturn += stats.avgReturn() * stats.totalRuns();
                stocks.add(new StockReplay(code, stats.totalRuns(), stats.wins(), stats.losses(),
                    stats.winRate(), stats.avgReturn(), stats.avgWinReturn(), stats.avgLossReturn(),
                    stats.results()));
            }

            if (cancelled(id)) {
                LOG.info("[replay] {} 已取消，不写结果", id);
                return;
            }

            double winRate = total > 0 ? (double) wins / total : 0;
            double avgReturn = total > 0 ? sumReturn / total : 0;
            long elapsed = System.currentTimeMillis() - t0;
            var outcome = new Outcome(id.value(), req.market().name(), req.from(), req.to(),
                List.copyOf(stocks), total, wins, losses, winRate, avgReturn, elapsed);
            storeResult(accountId, id, outcome);
            String summary = String.format("%d 只 / %d 次诊断 / 胜率 %.1f%% / 平均收益 %+.2f%%",
                stocks.size(), total, winRate * 100, avgReturn * 100);
            finishIfActive(id, RunStatus.SUCCEEDED, summary, null);
        } catch (RuntimeException | Error e) {
            LOG.warn("[replay] 失败 {}：{}", id, e.toString());
            finishIfActive(id, RunStatus.FAILED, null, reasonOf(e));
        } finally {
            cancellations.clear(id);
        }
    }

    /** 逐日回调：每个交易日跑之前检查取消，跑完更新进度（步数是事实，不估时间）。 */
    private final class ProgressSink implements DiagnosisReplayPort.StepSink {
        private final RunId id;
        private final String code;
        private final AtomicInteger steps;

        ProgressSink(RunId id, String code, AtomicInteger steps) {
            this.id = id;
            this.code = code;
            this.steps = steps;
        }

        @Override public boolean beforeDay(int done, int total, LocalDate date) {
            if (cancelled(id)) return false;
            runs.progress(id, code + " " + date + " (" + (done + 1) + "/" + total + ")",
                steps.get());
            return true;
        }

        @Override public void afterDay(int done, int total, LocalDate date) {
            steps.incrementAndGet();
        }
    }

    /** 取消判定：进程内信号（本副本立即停）或共享终态（别的副本取消了）。 */
    private boolean cancelled(RunId id) {
        if (cancellations.isCancelled(id.value())) return true;
        return runs.get(id).map(RunHandle::terminal).orElse(true);
    }

    private void storeResult(String accountId, RunId id, Outcome outcome) {
        if (objects == null) return;
        try {
            objects.put(RESULT_BUCKET, resultKey(accountId, id),
                JsonUtils.toJson(outcome.toJson()).getBytes(StandardCharsets.UTF_8),
                "application/json; charset=utf-8");
        } catch (Exception e) {
            // 结果 JSON 写失败不把已经跑完的重放改成失败：summary 里有关键数字。
            LOG.warn("[replay] 结果写入对象存储失败 {}：{}", id, e.getMessage());
        }
    }

    static String resultKey(String accountId, RunId id) {
        return DiagnosisRunService.accountSegment(accountId) + "/" + id.value() + "-replay.json";
    }

    private void finishIfActive(RunId id, RunStatus status, String summary, String error) {
        if (runs.get(id).map(RunHandle::terminal).orElse(true)) {
            LOG.info("[replay] {} 已是终态，丢弃本次执行结果", id);
            return;
        }
        try {
            runs.finish(id, status, summary, error);
        } catch (IllegalStateException e) {
            LOG.info("[replay] {} 落终态时状态已变化，丢弃结果：{}", id, e.getMessage());
        }
    }

    private static void validate(Request req) {
        if (req == null || req.market() == null) {
            throw new IllegalArgumentException("缺少 market");
        }
        if (req.codes().isEmpty()) {
            throw new IllegalArgumentException("没有可重放的股票");
        }
        if (req.codes().size() > MAX_CODES) {
            throw new IllegalArgumentException("一次最多 " + MAX_CODES + " 只股票（实际 "
                + req.codes().size() + " 只）");
        }
        if (req.from() == null || req.to() == null) {
            throw new IllegalArgumentException("缺少 from / to");
        }
        if (!req.to().isAfter(req.from())) {
            throw new IllegalArgumentException("截止日必须晚于起始日");
        }
        for (String code : req.codes()) {
            if (code == null || code.isBlank()) {
                throw new IllegalArgumentException("股票代码不得为空");
            }
        }
    }

    private static String title(Request req) {
        return "LLM 重放 " + req.market().name() + " " + req.codes().size() + " 只（"
            + req.from() + " → " + req.to() + "）";
    }

    private static String reasonOf(Throwable e) {
        String msg = e.getMessage();
        return "LLM 重放失败：" + (msg == null || msg.isBlank() ? e.getClass().getSimpleName() : msg);
    }
}
