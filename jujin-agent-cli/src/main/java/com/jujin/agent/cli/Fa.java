package com.jujin.agent.cli;

import picocli.CommandLine;
import picocli.CommandLine.Command;

import com.jujin.freeway.commons.json.JsonUtils;

import java.io.PrintStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

@Command(name = "fa", version = "0.1.12",
         description = "jujin-agent CLI — multi-market stock analysis",
         subcommands = {
             Fa.Diagnose.class, Fa.Batch.class, Fa.Trend.class, Fa.Report.class, Fa.Latest.class, Fa.AnalysisStats.class, Fa.Recent.class, Fa.ReRun.class, Fa.History.class, Fa.Memory.class, Fa.Quote.class, Fa.KLine.class, Fa.Indicator.class, Fa.Search.class, Fa.Score.class, Fa.Sector.class, Fa.Compare.class, Fa.Sentiment.class, Fa.Pulse.class, Fa.Watchlist.class, Fa.Portfolio.class, Fa.Overview.class, Fa.Screen.class, Fa.Alerts.class, Fa.Backtest.class, Fa.Strategy.class, Fa.PcFactor.class, Fa.PcTech.class, Fa.PcReady.class, Fa.PcStatus.class, Fa.PcReset.class, Fa.Status.class, Fa.Metrics.class, Fa.Scheduler.class, Fa.Dag.class, Fa.DataFeed.class, Fa.Collect.class, Fa.Profile.class,
             Fa.Data.class,
             CommandLine.HelpCommand.class
         },
         mixinStandardHelpOptions = true)
public class Fa implements Runnable {

    @CommandLine.Option(names = {"-u", "--url"},
        description = "API base URL (env: FA_API_URL, default http://localhost:8080/api)")
    static String apiBase = System.getenv().getOrDefault("FA_API_URL", "http://localhost:8080/api");

    static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10)).build();
    static final String BOLD = "\033[1m", GREEN = "\033[32m", YELLOW = "\033[33m";
    static final String RED = "\033[31m", CYAN = "\033[36m", RESET = "\033[0m";

    // ── Root 入口 ───────────────────────────────────────────────

    @Override public void run() { CommandLine.usage(this, System.out); }

    public static void main(String[] args) {
        try { System.setOut(new PrintStream(System.out, true, "UTF-8")); } catch (Exception e) {}
        int exitCode = new CommandLine(new Fa()).execute(args);
        System.exit(exitCode);
    }

    // ── Market detection ──────────────────────────────────

    static String mkt(String code) {
        if (code.matches("^0\\d{4}$")) return "HK";
        if (code.matches("^[A-Za-z]{1,5}$")) return "US";
        return "CN";
    }
    static String indPath(String code, String name, int bars) {
        return switch (mkt(code)) {
            case "US" -> "/us/indicator/" + code + "/" + name + "?bars=" + bars;
            case "HK" -> "/hk/indicator/" + code + "/" + name + "?bars=" + bars;
            default -> "/cn/indicator/" + code + "/" + name + "?bars=" + bars;
        };
    }

    // ── 诊股与报告 ──────────────────────────────────────────────
    @Command(name = "diag", aliases = "d", description = "诊断股票（SSE 流式进度，完整报告输出）")
    static class Diagnose implements Runnable {

        /** 流式消费进行中标记 — Ctrl-C 时提示服务端会继续完成并缓存。 */
        private static final java.util.concurrent.atomic.AtomicBoolean STREAMING =
            new java.util.concurrent.atomic.AtomicBoolean(false);
        private static volatile boolean shutdownHookRegistered;
        private static final Object CONSOLE_LOCK = new Object();
        /** 进度动画仅在交互终端启用——管道/重定向时 \r 清行会污染输出 */
        private static final boolean PROGRESS = System.console() != null;
        private static final char[] SPINNER = "⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏".toCharArray();

        /** --md/--json 配合 -o 的聚合缓冲。 */
        private final StringBuilder collected = new StringBuilder();

        @CommandLine.Parameters(paramLabel = "CODE", arity = "1..*",
            description = "股票代码（多个时尾部输出汇总表；选项请写在代码前）")
        String[] codes;
        @CommandLine.Option(names = {"-m", "--mode"}, description = "full/medium/light")
        String mode;
        @CommandLine.Option(names = {"--live"}, description = "增量输出各节点完整摘要")
        boolean live;
        @CommandLine.Option(names = {"-q", "--quiet"}, description = "仅输出决策行（脚本用）")
        boolean quiet;
        @CommandLine.Option(names = {"--json"}, description = "每行一条结果 JSON(NDJSON)")
        boolean json;
        @CommandLine.Option(names = {"--md"}, description = "Markdown 格式输出")
        boolean md;
        @CommandLine.Option(names = {"-o"}, description = "写入文件(--md/--json 多代码聚合)")
        String outFile;

        @Override public void run() {
            registerShutdownHook();
            boolean verbose = PROGRESS && !quiet && !json;
            var results = new ArrayList<ApiClient.DiagResult>();
            for (int i = 0; i < codes.length; i++) {
                String code = codes[i];
                if (codes.length > 1 && verbose)
                    println(CYAN + BOLD + "[" + (i + 1) + "/" + codes.length + "] " + code + RESET);
                ApiClient.DiagResult r = runOne(code, verbose);
                if (r == null) continue;
                results.add(r);
                if (json) emitLine(toJson(r));
                else if (quiet) emitQuiet(r);
                else if (md) emitOrCollect(toMarkdown(r));
                else displayDiagnosis(r);
            }
            flushCollected();
            if (!quiet && !json && !md && results.size() > 1) printSummaryTable(results);
        }

        // ── 单只诊断：流式进度 + 三段恢复语义 ──

        private ApiClient.DiagResult runOne(String code, boolean verbose) {
            var inflight = new java.util.concurrent.atomic.AtomicReference<Object[]>(null);
            var finished = new java.util.concurrent.atomic.AtomicBoolean(false);
            Thread ticker = null;
            if (verbose) {
                ticker = Thread.ofPlatform().daemon().start(() -> {
                    int f = 0;
                    while (!finished.get()) {
                        Object[] st = inflight.get();
                        if (st != null) {
                            long el = (System.currentTimeMillis() - (Long) st[2]) / 1000;
                            synchronized (CONSOLE_LOCK) {
                                if (finished.get()) break; // 锁内复检：避免晚于清行的残留打印
                                System.out.printf("\r  %s [%3d%%] %s (%ds)   ",
                                    SPINNER[f = (f + 1) % SPINNER.length], (Integer) st[1], st[0], el);
                            }
                        }
                        try { Thread.sleep(250); } catch (InterruptedException e) { break; }
                    }
                });
            }
            STREAMING.set(true);
            try {
                // 非交互/静默/机器格式：零进度输出
                java.util.function.Consumer<ApiClient.DiagSseEvent> listener = verbose ? ev -> {
                    synchronized (CONSOLE_LOCK) {
                        switch (ev.status()) {
                            case "start" -> inflight.set(new Object[]{
                                ev.label(), ev.progress(), System.currentTimeMillis()});
                            case "done" -> {
                                Object[] st = inflight.get();
                                long el = st != null ? (System.currentTimeMillis() - (Long) st[2]) / 1000 : 0;
                                inflight.set(null);
                                clearLine();
                                println("  " + GREEN + "✓" + RESET + " " + ev.label()
                                    + CYAN + " (" + el + "s)" + RESET);
                                if (live && !ev.message().isBlank()) printWrapped(ev.message(), 80, "      ");
                            }
                            case "error" -> {
                                inflight.set(null);
                                clearLine();
                                println("  " + RED + "✗" + RESET + " " + ev.label() + " — " + ev.message());
                            }
                        }
                    }
                } : null;
                var outcome = ApiClient.diagnoseStream(code, mode, listener);
                if (outcome.result() != null) {
                    if (outcome.likelyCacheReplay() && verbose)
                        println(YELLOW + "(当日缓存回放)" + RESET);
                    return outcome.result();
                }
                if (outcome.lastError() != null && !outcome.lastError().isBlank()) {
                    // 关键节点失败：服务端不入库，轮询无意义
                    if (!verbose) System.err.println("诊断失败 " + code + ": " + outcome.lastError());
                    else println(RED + "诊断失败 — " + outcome.lastError() + RESET);
                    return null;
                }
                // 连接中断：服务端继续跑完并落盘 → 轮询 latest，零重复成本
                if (verbose)
                    println(YELLOW + "\n连接中断，服务端将继续完成；轮询结果中(最长20分钟)..." + RESET);
                var polled = ApiClient.awaitLatestDiagnosis(code, 1200);
                if (polled != null) return polled;
                if (verbose) println(YELLOW + "轮询超时，回退同步诊断(最长10分钟)..." + RESET);
                return ApiClient.diagnose(code, mode);
            } finally {
                STREAMING.set(false);
                finished.set(true);
                if (ticker != null) ticker.interrupt();
                synchronized (CONSOLE_LOCK) { if (verbose) clearLine(); }
            }
        }

        private static void clearLine() { System.out.print("\r" + " ".repeat(100) + "\r"); }

        private static void registerShutdownHook() {
            if (shutdownHookRegistered) return;
            shutdownHookRegistered = true;
            Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().unstarted(() -> {
                if (STREAMING.get())
                    System.out.println("\n(服务端将继续完成本次诊断并缓存；稍后可用 fa latest <code> 查看)");
            }));
        }

        // ── 输出形态 ──

        /** 决策语义色：SELL/UNDERWEIGHT 红、BUY/OVERWEIGHT 绿、其余黄。 */
        static String decisionColor(String decision) {
            return decision.contains("SELL") || decision.contains("UNDERWEIGHT") ? RED
                : decision.contains("BUY") || decision.contains("OVERWEIGHT") ? GREEN : YELLOW;
        }

        private void emitQuiet(ApiClient.DiagResult r) {
            boolean tty = System.console() != null;
            String c = tty ? decisionColor(r.decision()) : "";
            String x = tty ? RESET : "";
            println(r.code() + " " + c + r.decision() + x + " " + r.confidence()
                + "% 仓位" + r.position() + "%");
        }

        private void emitLine(String s) {
            if (outFile != null) collected.append(s).append('\n');
            else println(s);
        }

        private void emitOrCollect(String block) {
            if (outFile != null) collected.append(block).append('\n');
            else println(block);
        }

        private void flushCollected() {
            if (outFile != null && collected.length() == 0) {
                println(YELLOW + "无结果可写入 " + outFile + RESET);
                return;
            }
            if (outFile != null) {
                try {
                    java.nio.file.Files.writeString(java.nio.file.Path.of(outFile), collected.toString());
                    println(GREEN + "已写入: " + outFile + RESET);
                } catch (Exception e) {
                    println(RED + "写入失败: " + e.getMessage() + RESET);
                }
            }
        }

        private static void printSummaryTable(List<ApiClient.DiagResult> rs) {
            println(BOLD + "━━━ 诊股汇总 ━━━" + RESET);
            int nameW = rs.stream().mapToInt(r -> displayWidth(r.name())).max().orElse(4);
            for (var r : rs) {
                println("  " + r.code() + " " + padCjk(r.name(), nameW)
                    + decisionColor(r.decision()) + BOLD + r.decision() + RESET
                    + "  置信度 " + r.confidence() + "%  仓位 " + r.position() + "%");
            }
        }

        /** 结果 JSON（NDJSON 单行）— 完整字段，无截断。 */
        static String toJson(ApiClient.DiagResult r) {
            var m = new LinkedHashMap<String, Object>();
            m.put("code", r.code()); m.put("name", r.name()); m.put("date", r.date());
            m.put("decision", r.decision()); m.put("confidence", r.confidence());
            m.put("position", r.position()); m.put("reasoning", r.reasoning());
            var arr = new ArrayList<Map<String, Object>>();
            for (var a : r.analysts())
                arr.add(Map.of("role", a.role(), "sentiment", a.sentiment(),
                    "confidence", a.confidence(), "summary", a.summary()));
            m.put("analystReports", arr);
            m.put("debateSummary", r.debateSummary());
            m.put("investmentPlan", r.investmentPlan());
            m.put("tradingPlan", r.tradingPlan());
            m.put("riskDebateSummary", r.riskDebateSummary());
            m.put("risk", r.risk());
            m.put("exitPlan", r.exitPlan());
            m.put("stockholdersPlan", r.stockholdersPlan());
            return JsonUtils.stringify(m);
        }

        /** Markdown 报告 — 完整内容无截断。 */
        static String toMarkdown(ApiClient.DiagResult r) {
            var sb = new StringBuilder();
            sb.append("# ").append(r.name()).append(" (").append(r.code()).append(") 诊股报告\n\n");
            sb.append("- 日期: ").append(r.date()).append('\n');
            sb.append("- 决策: **").append(r.decision()).append("**　置信度: ").append(r.confidence())
                .append("%　仓位: ").append(r.position()).append("%\n\n");
            if (!r.analysts().isEmpty()) {
                sb.append("## 分析师报告\n\n");
                for (var a : r.analysts()) {
                    String s = "bullish".equals(a.sentiment()) ? "▲ 看多"
                        : "bearish".equals(a.sentiment()) ? "▼ 看空" : "— 中性";
                    sb.append("### ").append(analystLabel(a.role())).append(' ').append(s)
                        .append("（置信度 ").append(a.confidence()).append("%）\n\n")
                        .append(a.summary()).append("\n\n");
                }
            }
            sb.append("## PM 决策\n\n").append(r.reasoning()).append("\n\n");
            if (!r.investmentPlan().isBlank()) sb.append("## 投资计划\n\n").append(r.investmentPlan()).append("\n\n");
            if (!r.tradingPlan().isBlank()) sb.append("## 交易计划\n\n").append(r.tradingPlan()).append("\n\n");
            if (!r.debateSummary().isBlank()) sb.append("## 多空辩论与裁决\n\n").append(r.debateSummary()).append("\n\n");
            if (!r.riskDebateSummary().isBlank()) sb.append("## 风险辩论\n\n").append(r.riskDebateSummary()).append("\n\n");
            if (!r.risk().isBlank()) sb.append("## 核心风险\n\n").append(r.risk()).append("\n\n");
            if (!r.exitPlan().isBlank()) sb.append("## 退出计划\n\n").append(r.exitPlan()).append("\n\n");
            if (!r.stockholdersPlan().isBlank()) sb.append("## 建仓方案\n\n").append(r.stockholdersPlan()).append('\n');
            return sb.toString();
        }
    }

    @Command(name = "batch", description = "批量诊股 / 量化评分")
    static class Batch implements Runnable {
        @CommandLine.Parameters(paramLabel = "MARKET", arity = "0..1") String market;
        @CommandLine.Option(names = {"-m", "--mode"}, description = "full/medium/light")
        String mode;
        @CommandLine.Option(names = {"--status"}, description = "查询批量诊股状态（需要 --batch-id）")
        String batchId;
        @CommandLine.Option(names = {"--id"}, description = "任务 ID（与 --status 配合）")
        String taskId;
        // ── 量化评分选项 ──
        @CommandLine.Option(names = {"--score"}, description = "启动全量量化评分（无 LLM）")
        boolean score;
        @CommandLine.Option(names = {"--scores"}, description = "查询评分结果")
        boolean queryScores;
        @CommandLine.Option(names = {"--top"}, description = "返回前 N 名（默认 50）")
        int topN = 50;
        @CommandLine.Option(names = {"--strategy"}, description = "策略筛选: aigu/value/momentum/garp")
        String strategy;
        @CommandLine.Option(names = {"--scoredate"}, description = "评分日期（默认 latest）")
        String scoreDate;
        @CommandLine.Option(names = {"--recommend"}, description = "查看今日荐股")
        boolean recommend;
        @Override public void run() {
            // ── 今日荐股 ──
            if (recommend) {
                String source = strategy != null ? strategy : "overall";
                var picks = ApiClient.recommendations(source);
                if (picks.isEmpty()) { println(YELLOW + "暂无荐股数据" + RESET); return; }
                String title = "overall".equals(source) ? "今日荐股" : source + " 荐股";
                println(BOLD + "━━━ " + title + " ━━━" + RESET);
                for (var r : picks) {
                    String color = "SELL".equals(r.signal()) ? RED : "BUY".equals(r.signal()) ? GREEN
                        : "OVERWEIGHT".equals(r.signal()) ? GREEN : YELLOW;
                    println("  " + r.code() + " " + r.name() + "  " + color + r.signal() + RESET + " (" + String.format("%.1f", r.score()) + ")");
                    println("    " + r.reason());
                }
                return;
            }
            // ── 全量量化评分 ──
            if (score) {
                var status = ApiClient.batchRun();
                if (status == null) return;
                println(GREEN + "量化评分已启动" + RESET);
                println("状态: " + status);
                println("已评分: " + ApiClient.batchTotalScored() + " 只股票");
                return;
            }
            if (queryScores) {
                var scores = ApiClient.scores(topN, strategy, scoreDate);
                if (scores.isEmpty()) { println(YELLOW + "暂无评分数据" + RESET); return; }
                println(BOLD + "━━━ 量化评分 Top " + topN + " ━━━" + RESET);
                println("策略: " + (strategy != null ? strategy : "全部"));
                for (int i = 0; i < scores.size() && i < topN; i++) {
                    var s = scores.get(i);
                    double cs = strategy != null ? switch (strategy) {
                        case "momentum" -> s.momentumScore();
                        case "garp" -> s.garpScore();
                        case "aigu" -> s.aiguScore();
                        default -> s.valueScore();
                    } : s.valueScore();
                    String color = cs >= 70 ? GREEN : cs >= 55 ? YELLOW : RESET;
                    // 艾古：分数排名 ≠ 实际可买——附形态判定与被拦下的条件
                    String mark = "";
                    if ("aigu".equals(strategy)) {
                        mark = s.aiguPattern() ? "  " + GREEN + "✓形态通过" + RESET
                            : "  " + YELLOW + "✗" + s.aiguFail() + RESET;
                    }
                    println("  " + (i+1) + ". " + s.code() + " " + s.name()
                        + "  " + color + String.format("%.1f", cs) + RESET
                        + "  技术:" + String.format("%.0f", s.techScore())
                        + " 基本:" + String.format("%.0f", s.fundamentalScore())
                        + " 情绪:" + String.format("%.0f", s.sentimentScore())
                        + " 资金:" + String.format("%.0f", s.flowScore())
                        + mark);
                }
                return;
            }
            // ── 传统 LLM 批量诊股 ──
            if (market == null) {
                println(RED + "需要指定市场 (CN/US/HK) 或使用 --score/--scores" + RESET);
                return;
            }
            if (batchId != null) {
                // 旧 LLM 批量状态端点已改为 codes 查询；此处对齐当前批量系统（GET /api/batch/status）
                String json = get("/batch/status", "GET");
                if (json == null) return;
                println(BOLD + "━━━ 批量评分状态 ━━━" + RESET);
                println("运行中:   " + extractStr(json, "running"));
                String st = extractStr(json, "status");
                if (st == null || st.isBlank()) st = "idle";
                println("状态:     " + st);
                String scored = extractStr(json, "totalScored");
                println("已评分:   " + (scored != null && !scored.isBlank() ? scored : "0"));
                return;
            }
            String q = mode != null ? "?mode=" + mode : "";
            String json = get("/analysis/batch/" + market + q);
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            println(BOLD + "━━━ 批量诊股 " + market + " ━━━" + RESET);
            var results = extractArray(json, "results");
            if (!results.isEmpty()) {
                println("股票数: " + results.size());
                for (String r : results) {
                    String c = extractStr(r, "code"), dec = extractStr(r, "decision");
                    String conf = extractStr(r, "confidence");
                    String color = dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
                    println("  " + c + "  " + color + dec + RESET + "  " + conf + "%");
                }
            }
        }
    }

    @Command(name = "trend", description = "诊断趋势")
    static class Trend implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @Override public void run() {
            String json = get("/analysis/" + code + "/trend");
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            // 后端返回 {code, decision, confidence, position, trend, hasPrevious}
            println(BOLD + "━━━ " + code + " 诊断趋势 ━━━" + RESET);
            println("股票:     " + attr(json, "code"));
            println("决策:     " + attr(json, "decision") + "  置信度: " + attr(json, "confidence") + "%  仓位: " + attr(json, "position") + "%");
            String dir = attr(json, "trend");
            if (!dir.isEmpty()) println("趋势方向: " + dir);
            println("有历史:   " + attr(json, "hasPrevious"));
        }
    }

    @Command(name = "report", description = "诊断报告（完整版 HTML，保存到 outputs/reports/）")
    static class Report implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @Override public void run() {
            // 后端 /report 直读落盘文件返回 text/html 原文（1.5.x 起契约）—
            // 旧实现按 {html:…} JSON 解析恒"无内容"。
            String html = get("/analysis/" + code + "/report");
            if (html == null) return;
            if (html.isBlank()) { println(YELLOW + "无诊断报告内容" + RESET); return; }
            if (html.trim().startsWith("{") && html.contains("\"error\"")) { err(html); return; }
            try {
                // CLI 不依赖 data 模块 — 与后端约定一致的 ~/.jujin-agent/outputs/reports
                var out = java.nio.file.Path.of(System.getProperty("user.home"),
                    ".jujin-agent", "outputs", "reports");
                java.nio.file.Files.createDirectories(out);
                String ts = java.time.LocalDateTime.now()
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
                var file = out.resolve(code + "_" + ts + ".html");
                java.nio.file.Files.writeString(file, html);
                println(GREEN + "报告已保存: " + file + RESET + " (" + html.length() + " bytes)");
            } catch (Exception e) {
                println(RED + "报告写入失败: " + e.getMessage() + RESET);
            }
        }
    }

    @Command(name = "latest", description = "获取最新诊断结果")
    static class Latest implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @Override public void run() {
            var r = ApiClient.diagnoseLatest(code);
            if (r == null) { println(YELLOW + "无诊断记录" + RESET); return; }
            displayDiagnosis(r);
        }
    }

    @Command(name = "stats", description = "分析引擎统计")
    static class AnalysisStats implements Runnable {
        @Override public void run() {
            String json = get("/analysis/stats");
            if (json == null) return;
            println(BOLD + "━━━ 分析引擎统计 ━━━" + RESET);
            println("记忆条目:   " + extractStr(json, "memoryEntries"));
            println("市场:       " + extractStr(json, "markets"));
        }
    }

    @Command(name = "recent", description = "最近诊断记录")
    static class Recent implements Runnable {
        @CommandLine.Option(names = {"-l", "--limit"}, description = "条数 (默认 10)")
        int limit = 10;
        @Override public void run() {
            String json = get("/analysis/latest?limit=" + limit);
            if (json == null) return;
            var entries = extractArray(json, null);
            if (entries.isEmpty()) { println(YELLOW + "无诊断记录" + RESET); return; }
            println(CYAN + BOLD + "━━━ 最近诊断 (" + entries.size() + ") ━━━" + RESET);
            for (String e : entries) {
                String c = extractStr(e, "code"), d = extractStr(e, "date");
                String dec = extractStr(e, "decision"), conf = extractStr(e, "confidence");
                String color = dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
                println("  " + c + "  " + d + "  " + color + dec + RESET + "  " + conf + "%");
            }
        }
    }

    @Command(name = "rerun", description = "重新诊股")
    static class ReRun implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @CommandLine.Option(names = {"-m", "--mode"}, description = "full/medium/light")
        String mode;
        @Override public void run() {
            String q = mode != null ? "?mode=" + mode : "";
            String json = get("/analysis/" + code + "/rerun" + q, "POST");
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            println(GREEN + "重新诊股完成: " + attr(json, "rerun") + " → " + attr(json, "decision")
                + "  " + attr(json, "confidence") + "%  仓位:" + attr(json, "position") + "%" + RESET);
        }
    }

    @Command(name = "history", aliases = "hist", description = "诊股历史",
             subcommands = {History.Range.class})
    static class History implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @CommandLine.Option(names = {"-l", "--limit"}, description = "条数 (默认 10)")
        int limit = 10;
        @Override public void run() {
            String json = get("/analysis/" + code + "/history?limit=" + limit);
            if (json == null) return;
            var entries = extractArray(json, null);
            if (entries.isEmpty()) { println(YELLOW + "无历史记录" + RESET); return; }
            println(CYAN + BOLD + "━━━ " + code + " 诊股历史 ━━━" + RESET);
            for (String e : entries) {
                String d = extractStr(e, "date"), dec = extractStr(e, "decision");
                String conf = extractStr(e, "confidence"), pos = extractStr(e, "position");
                String color = dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
                println("  " + d + "  " + color + dec + RESET + "  " + conf + "%  " + pos + "%");
            }
        }

        @Command(name = "range", aliases = "r", description = "跨股票历史查询")
        static class Range implements Runnable {
            @CommandLine.Option(names = {"-m", "--market"}, description = "市场 CN/US/HK", required = true)
            String market;
            @CommandLine.Option(names = {"-s", "--style"}, description = "投资风格")
            String style;
            @CommandLine.Option(names = {"-f", "--from"}, description = "开始日期 YYYY-MM-DD")
            String from;
            @CommandLine.Option(names = {"-t", "--to"}, description = "结束日期 YYYY-MM-DD")
            String to;
            @CommandLine.Option(names = {"-l", "--limit"}, description = "条数 (默认 20)")
            int limit = 20;
            @Override public void run() {
                String q = "?market=" + market + "&limit=" + limit;
                if (style != null) q += "&style=" + style;
                if (from != null) q += "&from=" + from;
                if (to != null) q += "&to=" + to;
                String json = get("/analysis/history" + q);
                if (json == null) return;
                var entries = extractArray(json, "entries");
                if (entries.isEmpty()) { println(YELLOW + "无历史记录" + RESET); return; }
                println(CYAN + BOLD + "━━━ 跨股票历史 (" + extractStr(json, "count") + ") ━━━" + RESET);
                for (String e : entries) {
                    String c = extractStr(e, "code"), d = extractStr(e, "date");
                    String dec = extractStr(e, "decision"), conf = extractStr(e, "confidence");
                    String color = dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
                    println("  " + c + "  " + d + "  " + color + dec + RESET + "  " + conf + "%");
                }
            }
        }
    }

    @Command(name = "memory", aliases = "mem", description = "记忆与反思管理",
             subcommands = {Memory.List.class, Memory.Show.class, Memory.Reflect.class, Memory.Delete.class})
    static class Memory implements Runnable {
        @Override public void run() { CommandLine.usage(this, System.out); }

        @Command(name = "list", aliases = "l", description = "列出所有记忆条目")
        static class List implements Runnable {
            @Override public void run() {
                var entries = ApiClient.memoryList();
                if (entries.isEmpty()) { println(YELLOW + "无记忆条目" + RESET); return; }
                println(CYAN + BOLD + "━━━ 记忆条目 (" + entries.size() + ") ━━━" + RESET);
                for (var e : entries) {
                    String dec = e.decision(), color = dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
                    String tag = e.pending() ? YELLOW + " [待反思]" + RESET : "";
                    println("  " + e.code() + "  " + e.date() + "  " + color + dec + RESET + "  " + e.confidence() + "%"
                        + (!e.rawReturn().isEmpty() ? "  收益:" + e.rawReturn() : "") + tag);
                }
            }
        }

        @Command(name = "show", aliases = "s", description = "查看单条记忆")
        static class Show implements Runnable {
            @CommandLine.Parameters(paramLabel = "CODE") String code;
            @Override public void run() {
                var entries = ApiClient.memoryGet(code);
                if (entries.isEmpty()) { println(YELLOW + "无此记忆" + RESET); return; }
                var m = entries.get(0);
                println(GREEN + BOLD + "━━━ 记忆: " + m.code() + " ━━━" + RESET);
                println("日期:     " + m.date());
                println("决策:     " + m.decision() + "  置信度: " + m.confidence() + "%");
                if (m.pending()) println(YELLOW + "状态:     待反思中" + RESET);
                if (!m.rawReturn().isEmpty()) println("收益:     " + m.rawReturn());
                if (!m.reflection().isEmpty()) { println(BOLD + "反思:" + RESET); printWrapped(m.reflection(), 80, "  "); }
            }
        }

        @Command(name = "reflect", aliases = "r", description = "触发反思")
        static class Reflect implements Runnable {
            @CommandLine.Parameters(paramLabel = "CODE") String code;
            @CommandLine.Option(names = {"-m", "--market"}, description = "市场 CN/US/HK")
            String market;
            @Override public void run() {
                String q = market != null ? "?market=" + market : "";
                String json = get("/memory/" + code + "/reflect" + q, "POST");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(GREEN + "反思完成: " + attr(json, "rawReturn") + "  α:" + attr(json, "alphaReturn") + RESET);
                println("反思内容:");
                printWrapped(attr(json, "reflection"), 80, "  ");
            }
        }

        @Command(name = "delete", aliases = "d", description = "删除记忆条目")
        static class Delete implements Runnable {
            @CommandLine.Parameters(paramLabel = "CODE") String code;
            @Override public void run() {
                String json = get("/memory/" + code, "DELETE");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(GREEN + "已删除: " + code + RESET);
            }
        }
    }

    // ── 行情查询 ────────────────────────────────────────────────
    @Command(name = "quote", aliases = "q", description = "实时行情（自动识别 CN/US/HK）")
    static class Quote implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @Override public void run() {
            var q = ApiClient.quote(code);
            if (q == null) { println(RED + "查询失败" + RESET); return; }
            println(GREEN + BOLD + "━━━ " + q.name() + " (" + q.code() + ") [" + q.market() + "]" + RESET);
            println("现价:   " + fmt(q.price()) + "  昨收: " + fmt(q.prevClose()));
            println("最高:   " + fmt(q.high()) + "  最低: " + fmt(q.low()));
            println("PE:     " + fmt(q.pe()) + "  PB: " + fmt(q.pb()));
            println("PE(TTM): " + fmt(q.peTtm()));
        }
    }

    @Command(name = "kline", aliases = "k", description = "K 线数据")
    static class KLine implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @CommandLine.Option(names = {"-b", "--bars"}, description = "条数 (默认 30)")
        int bars = 30;
        @Override public void run() {
            var items = ApiClient.kline(code, mkt(code), bars);
            if (items.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
            println(CYAN + BOLD + "━━━ " + code + " K线 (最近" + items.size() + "条) ━━━" + RESET);
            for (var b : items) {
                String ch = fmtChg(String.format("%.2f", b.close()), String.format("%.2f", b.open()));
                println("  " + b.date() + "  O:" + pad(String.format("%.2f", b.open()), 8)
                    + " H:" + pad(String.format("%.2f", b.high()), 8)
                    + " L:" + pad(String.format("%.2f", b.low()), 8)
                    + " C:" + pad(String.format("%.2f", b.close()), 8) + ch
                    + "  Vol:" + b.volume());
            }
        }
    }

    @Command(name = "indicator", aliases = "i", description = "技术指标")
    static class Indicator implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @CommandLine.Option(names = {"-n", "--name"}, description = "macd/rsi/kdj/boll/ma", required = true)
        String name;
        @CommandLine.Option(names = {"-b", "--bars"}, description = "周期 (默认 120)")
        int bars = 120;
        @Override public void run() {
            String json = get(indPath(code, name, bars));
            if (json == null) return;
            var items = extractArray(json, "data");
            if (items.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
            println(CYAN + BOLD + "━━━ " + code + " " + name.toUpperCase() + " ━━━" + RESET);
            for (String item : items.subList(Math.max(0, items.size()-15), items.size())) {
                String d = attr(item, "date");
                String line = "  " + d;
                for (var entry : extractFields(item).entrySet())
                    if (!entry.getKey().equals("date"))
                        line += "  " + entry.getKey() + "=" + entry.getValue();
                println(line);
            }
        }
    }

    @Command(name = "search", aliases = "s", description = "搜索股票")
    static class Search implements Runnable {
        @CommandLine.Parameters(paramLabel = "QUERY") String query;
        @CommandLine.Option(names = {"-l", "--limit"}, description = "最大结果数 (默认 10)")
        int limit = 10;
        @Override public void run() {
            var items = ApiClient.search(query);
            if (items.isEmpty()) { println(YELLOW + "无匹配结果" + RESET); return; }
            println(CYAN + BOLD + "━━━ 搜索结果: " + items.size() + " 条 ━━━" + RESET);
            for (var r : items)
                println("  " + r.code() + "  " + r.name() + "  [" + r.market() + "]");
        }
    }

    @Command(name = "score", description = "单只股票多策略评分 + 因子明细")
    static class Score implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE", description = "股票代码") String code;
        @CommandLine.Option(names = {"-s", "--strategy"},
            description = "筛选策略: aigu/value/momentum/garp")
        String strategy;
        @Override public void run() {
            var r = ApiClient.strategyScore(code, strategy);
            if (r == null) { println(RED + "评分失败" + RESET); return; }

            String name = !r.name().isBlank() ? r.name() : code;
            println(CYAN + BOLD + "━━━ " + name + " (" + code + ") ━━━" + RESET);
            if (!r.industry().isBlank()) println("行业: " + r.industry());
            println("");

            // 四策略评分表
            var scores = r.scores();
            println(BOLD + "综合评分" + RESET);
            printScoreBar("艾古  ", scores.getOrDefault("aigu", 0.0));
            printScoreBar("价值  ", scores.getOrDefault("value", 0.0));
            printScoreBar("动量  ", scores.getOrDefault("momentum", 0.0));
            printScoreBar("GARP  ", scores.getOrDefault("garp", 0.0));
            println("");

            // 路线图
            println("路线图阶段: " + Math.round(r.roadmapStage()));

            // 因子明细
            printFactors(r.factors());
        }

        private void printScoreBar(String label, double v) {
            int n = Math.min(40, (int) (v / 2.5));
            var bar = new StringBuilder();
            for (int i = 0; i < 40; i++) bar.append(i < n ? "█" : "░");
            String color = v >= 55 ? GREEN : v >= 45 ? YELLOW : RED;
            println("  " + label + " " + color + String.format("%5.1f", v) + RESET + "  " + bar);
        }

        @SuppressWarnings("unchecked")
        private void printFactors(Object factorsObj) {
            if (!(factorsObj instanceof Map)) return;
            var factors = (Map<String, Object>) factorsObj;

            // 模式A: 指定了 strategy → factors 是 {count, items: [{factor, weight, intensity, ...}]}
            if (factors.containsKey("items")) {
                var items = (List<Map<String, Object>>) factors.get("items");
                if (items == null || items.isEmpty()) return;
                println("");
                println(BOLD + "因子明细 (按权重排序)" + RESET);
                for (var item : items) {
                    String fname = String.valueOf(item.getOrDefault("factor", "?"));
                    double w = toDouble(item.get("weight"));
                    Object iv = item.get("intensity");
                    String dir = String.valueOf(item.getOrDefault("direction", ""));
                    String cat = String.valueOf(item.getOrDefault("category", ""));
                    if (iv instanceof Double d) {
                        println(String.format("  %-20s %6.1f  w=%+.3f %s  [%s]",
                            fname, d, w, dir, cat));
                    } else {
                        println(String.format("  %-20s %6s  w=%+.3f %s  [%s]",
                            fname, "N/A", w, dir, cat));
                    }
                }
                return;
            }

            // 模式B: 默认摘要 → factors 是 {AIGU: {...}, 技术: {...}, ...}
            println("");
            println(BOLD + "核心里程碑因子" + RESET);
            for (var entry : factors.entrySet()) {
                println("  " + YELLOW + "▸ " + entry.getKey() + RESET);
                if (entry.getValue() instanceof Map m) {
                    var sb = new StringBuilder("    ");
                    m.forEach((k, v) -> {
                        if (v instanceof Double d)
                            sb.append(String.format("%s:%.0f  ", k, d));
                    });
                    println(sb.toString().strip());
                }
            }
        }

        private static double toDouble(Object v) {
            if (v instanceof Number n) return n.doubleValue();
            return 0;
        }
    }

    @Command(name = "sector", description = "板块/行业数据",
             subcommands = {Sector.Trend.class, Sector.Acceleration.class})
    static class Sector implements Runnable {
        @Override public void run() { CommandLine.usage(this, System.out); }

        @Command(name = "trend", aliases = "t", description = "板块趋势")
        static class Trend implements Runnable {
            @CommandLine.Option(names = {"-l", "--limit"}, description = "条数 (默认 10)")
            int limit = 10;
            @CommandLine.Option(names = {"-s", "--source"}, description = "数据源 (push2/derived)")
            String source;
            @Override public void run() {
                String q = "?limit=" + limit;
                if (source != null) q += "&source=" + source;
                String json = get("/sectors/trend" + q);
                if (json == null) return;
                var items = extractArray(json, "hottest");
                if (items.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
                println(CYAN + BOLD + "━━━ 板块趋势 (hottest) ━━━" + RESET);
                for (String item : items)
                    println("  " + extractStr(item, "name") + "  热度:" + extractStr(item, "heat")
                        + "  出现:" + extractStr(item, "appearanceDays") + "天  均涨幅:" + extractStr(item, "avgChangePct"));
            }
        }

        @Command(name = "acc", aliases = "acceleration", description = "板块加速度（动量排序）")
        static class Acceleration implements Runnable {
            @CommandLine.Option(names = {"-l", "--limit"}, description = "条数 (默认 10)")
            int limit = 10;
            @Override public void run() {
                String json = get("/sectors/acceleration?limit=" + limit);
                if (json == null) return;
                var items = extractArray(json, "entries");
                if (items.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
                println(CYAN + BOLD + "━━━ 板块加速度 ━━━" + RESET);
                for (String item : items)
                    println("  " + extractStr(item, "name") + "  热度:" + extractStr(item, "heat")
                        + " Δ:" + extractStr(item, "delta") + "  " + extractStr(item, "trend")
                        + "  均涨:" + extractStr(item, "avgChange") + "%  连续:" + extractStr(item, "consecutiveDays") + "天");
            }
        }
    }

    @Command(name = "compare", description = "多股对比")
    static class Compare implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODES", arity = "2..", description = "至少 2 只股票代码")
        List<String> codes;
        @Override public void run() {
            String q = "?codes=" + String.join(",", codes);
            String json = get("/compare" + q);
            if (json == null) return;
            var stocks = extractArray(json, "stocks");
            if (stocks.isEmpty()) return;
            println(CYAN + BOLD + "━━━ 对比 ━━━" + RESET);
            for (String s : stocks) {
                String c = extractStr(s, "code"), dec = extractStr(s, "decision");
                String conf = extractStr(s, "confidence"), pos = extractStr(s, "position");
                String color = dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
                println("  " + c + "  " + color + dec + RESET + "  " + conf + "%  " + pos + "%");
            }
        }
    }

    @Command(name = "sentiment", description = "情绪温度计")
    static class Sentiment implements Runnable {
        @CommandLine.Parameters(paramLabel = "MARKET") String market;
        @Override public void run() {
            String json = get("/sentiment/" + market);
            if (json == null) return;
            println(BOLD + "━━━ " + market + " 情绪 ━━━" + RESET);
            println("看多:   " + extractStr(json, "bullish") + "  看空: " + extractStr(json, "bearish"));
            println("中性:   " + extractStr(json, "neutral") + "  温度: " + extractStr(json, "temperature"));
        }
    }

    @Command(name = "pulse", description = "市场脉动")
    static class Pulse implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @Override public void run() {
            String json = get("/pulse/" + code);
            if (json == null) return;
            println(BOLD + "━━━ " + code + " 脉动 ━━━" + RESET);
            println("行情:   " + attr(json, "quote").trim().replace("\\n", "\n        "));
            String ld = rawAttr(json, "lastDiagnosis");
            if (!ld.isEmpty()) {
                String dec = between(ld, "\"decision\":\"", "\"");
                String conf = between(ld, "\"confidence\":", ",");
                println("上次:   " + (dec.isEmpty() ? "—" : dec + "  " + conf.strip() + "%"));
            }
        }
    }

    // ── 自选与持仓 ──────────────────────────────────────────────
    @Command(name = "watchlist", aliases = "w", description = "自选管理")
    static class Watchlist implements Runnable {
        @CommandLine.Parameters(paramLabel = "MARKET") String market;
        @CommandLine.Option(names = {"-a", "--add"}, description = "添加代码（逗号分隔）")
        String add;
        @CommandLine.Option(names = {"-r", "--remove"}, description = "删除代码")
        String remove;
        @Override public void run() {
            if (add != null) {
                // 后端是全量保存语义 — 只发新码会把旧自选清空（与 -r 同款读-改-写）。
                String cur = get("/watchlist/" + market);
                var merged = new LinkedHashSet<String>();
                for (String s0 : extractArrayStr(cur == null ? "" : cur, "stocks").split(","))
                    if (!s0.trim().isEmpty()) merged.add(s0.trim());
                for (String s0 : add.split(",")) if (!s0.trim().isEmpty()) merged.add(s0.trim());
                get("/watchlist/" + market + "?stocks=" + encode(String.join(",", merged)), "POST");
                println(GREEN + "已添加: " + add + " → " + market + RESET);
            } else if (remove != null) {
                String cur = get("/watchlist/" + market);
                var keep = new ArrayList<String>();
                for (String s : extractArrayStr(cur, "stocks").split(","))
                    if (!s.trim().equals(remove) && !s.trim().isEmpty()) keep.add(s.trim());
                get("/watchlist/" + market + "?stocks=" + encode(String.join(",", keep)), "POST");
                println(RED + "已删除: " + remove + RESET);
            } else {
                String json = get("/watchlist/" + market);
                if (json == null) return;
                String raw = extractArrayStr(json, "stocks");
                println(CYAN + BOLD + "━━━ " + market + " 自选 ━━━" + RESET);
                for (String s : raw.split(",")) println("  " + s.trim());
            }
        }
    }

    @Command(name = "portfolio", aliases = "pf", description = "虚拟持仓",
             subcommands = {Portfolio.Execute.class})
    static class Portfolio implements Runnable {
        @Override public void run() {
            String json = get("/portfolio");
            if (json == null) return;
            println(BOLD + "━━━ 虚拟持仓 ━━━" + RESET);
            println("现金:   " + extractStr(json, "cash"));
            println("收益:   " + extractStr(json, "pnl") + "  " + extractStr(json, "pnlPct"));
            String holdingsStr = extractArrayStr(json, "holdings");
            if (!holdingsStr.isEmpty()) {
                println(BOLD + "持仓:" + RESET);
                for (String h : holdingsStr.split("\\},\\{")) {
                    String c = between(h, "\"code\":\"", "\"");
                    String n = between(h, "\"name\":\"", "\"");
                    String s = between(h, "\"shares\":", ",");
                    if (!c.isEmpty()) println("  " + c + "  " + n + "  " + s + "股");
                }
            }
        }

        @Command(name = "execute", aliases = "x", description = "执行交易")
        static class Execute implements Runnable {
            @CommandLine.Option(names = {"-c", "--code"}, description = "股票代码", required = true)
            String code;
            @CommandLine.Option(names = {"-d", "--decision"}, description = "BUY/HOLD/SELL", required = true)
            String decision;
            @CommandLine.Option(names = {"--conf"}, description = "置信度 0-100")
            String confidence;
            @CommandLine.Option(names = {"--pos"}, description = "仓位百分比")
            String position;
            @CommandLine.Option(names = {"-m", "--mode"}, description = "full/medium/light")
            String mode;
            @Override public void run() {
                String q = "?code=" + encode(code) + "&decision=" + encode(decision);
                if (confidence != null) q += "&confidence=" + confidence;
                if (position != null) q += "&position=" + position;
                if (mode != null) q += "&mode=" + mode;
                String json = get("/portfolio/execute" + q, "POST");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(GREEN + "交易执行: " + attr(json, "trade") + " " + encode(code)
                    + "  现金: " + attr(json, "cash") + RESET);
            }
        }
    }

    @Command(name = "overview", description = "自选概览（含实时行情）")
    static class Overview implements Runnable {
        @CommandLine.Parameters(paramLabel = "MARKET") String market;
        @Override public void run() {
            var stocks = ApiClient.overview(market);
            if (stocks.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
            println(CYAN + BOLD + "━━━ " + market + " 概览 ━━━" + RESET);
            for (var s : stocks) {
                String ch = String.format("%+.2f%%", s.changePct());
                String color = s.changePct() > 0 ? GREEN : "";
                println("  " + s.code() + "  " + s.name() + "  " + String.format("%.2f", s.price())
                    + color + " " + ch + RESET + " " + s.decision());
            }
        }
    }

    @Command(name = "screen", description = "A 股选股信号")
    static class Screen implements Runnable {
        @Override public void run() {
            String json = get("/screen");
            if (json == null) return;
            var items = extractArray(json, null);
            if (items.isEmpty()) { println(YELLOW + "无信号" + RESET); return; }
            println(CYAN + BOLD + "━━━ 选股信号 ━━━" + RESET);
            for (String item : items)
                println("  " + extractStr(item, "code") + "  " + extractStr(item, "screenerName")
                    + "  得分: " + extractStr(item, "score") + "  " + extractStr(item, "reason"));
        }
    }

    @Command(name = "alerts", description = "价格预警")
    static class Alerts implements Runnable {
        @CommandLine.Option(names = {"-a", "--add"}, description = "添加预警（股票代码）")
        String add;
        @CommandLine.Option(names = {"-p", "--price"}, description = "触发价格")
        String price;
        @CommandLine.Option(names = {"-d", "--dir"}, description = "方向: above/below")
        String dir;
        @CommandLine.Option(names = {"-r", "--remove"}, description = "删除预警（代码）")
        String remove;
        @Override public void run() {
            if (add != null) {
                if (price == null) { println(RED + "必须指定 --price" + RESET); return; }
                get("/alerts?code=" + add + "&target=" + price + "&direction=" + (dir != null ? dir : "above"), "POST");
                println(GREEN + "已添加预警: " + add + " " + (dir != null ? dir : "above") + " " + price + RESET);
            } else if (remove != null) {
                get("/alerts/remove?code=" + remove);
                println(RED + "已删除预警: " + remove + RESET);
            } else {
                String json = get("/alerts");
                if (json == null) return;
                var items = extractArray(json, null);
                if (items.isEmpty()) { println(YELLOW + "无预警" + RESET); return; }
                println(CYAN + BOLD + "━━━ 价格预警 ━━━" + RESET);
                for (String item : items)
                    println("  " + extractStr(item, "code") + "  " + extractStr(item, "direction") + " " + extractStr(item, "targetPrice"));
            }
        }
    }

    // ── 量化与回测 ──────────────────────────────────────────────

    /**
     * fa backtest --strategy — 策略回测（两步骤回测的「步骤二」）。
     *
     * <p>流程：
     * <ol>
     *   <li>POST /api/backtest/run 提交任务 → 获取 runId（202 立即返回）</li>
     *   <li>轮询 GET /api/backtest/progress?runId=xxx 每秒一次，
     *       实时显示当前到达的日期和进度</li>
     *   <li>running=false 后，GET /api/backtest/latest 取回测结果</li>
     *   <li>打印总收益/夏普/最大回撤/胜率 + 每日仓位变动明细</li>
     * </ol>
     *
     * <p>要求回测前先执行 {@code fa precompute} 完成步骤一。
     * 同 CLI 进程支持多次提交，每个回测独立 runId。
     */
    @Command(name = "backtest", aliases = "b", description = "回测 [code] 或 batch [market] 或 --strategy")
    static class Backtest implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE/MARKET", arity = "0..1") String param;
        @CommandLine.Option(names = {"-f", "--from"}, description = "开始日期 YYYY-MM-DD")
        String from;
        @CommandLine.Option(names = {"-t", "--to"}, description = "结束日期 YYYY-MM-DD")
        String to;
        @CommandLine.Option(names = {"--batch"}, description = "批量回测所有自选")
        boolean batch;
        @CommandLine.Option(names = {"--csv"}, description = "以 CSV 格式输出批量回测")
        boolean csv;
        // ── 策略回测 ──
        @CommandLine.Option(names = {"--strategy"}, description = "策略回测: aigu/value/momentum/garp")
        String strategy;
        @CommandLine.Option(names = {"--topN"}, description = "持仓数量 (默认 5)")
        int topN = 5;
        @CommandLine.Option(names = {"--latest"}, description = "查看最近策略回测结果")
        boolean latest;
        @CommandLine.Option(names = {"--timing5"}, description = "择时满仓阈值 (默认 75；aigu/value 策略豁免择时)")
        int timing5 = 75;
        @CommandLine.Option(names = {"--timing3"}, description = "择时半仓阈值 (默认 60；aigu/value 策略豁免择时)")
        int timing3 = 60;
        @CommandLine.Option(names = {"--timing1"}, description = "择时谨慎阈值 (默认 45)")
        int timing1 = 45;
        @CommandLine.Option(names = {"--positions", "-p"}, description = "显示每日仓位变动")
        boolean showPositions;
        @CommandLine.Option(names = {"--list", "-l"}, description = "查看历史回测结果列表")
        boolean listMode;
        @CommandLine.Option(names = {"--result"}, description = "按 runId 查看某次回测详情")
        String resultId;
        @Override public void run() {
            if (listMode) {
                String json = get("/backtest/results?limit=20");
                if (json == null) return;
                var results = extractArray(json, "results");
                for (String r : results) {
                    System.out.printf("  %s  %-8s  %s→%s  收益%s  夏普%s  交易%s%n",
                        extractStr(r, "runId"),
                        extractStr(r, "strategy"),
                        extractStr(r, "start"), extractStr(r, "end"),
                        pct(extractStr(r, "totalReturn")),
                        extractStr(r, "sharpe"),
                        extractStr(r, "trades"));
                }
                return;
            }
            if (resultId != null && !resultId.isBlank()) {
                String json = get("/backtest/results/" + resultId);
                if (json == null) return;
                printBacktestResult(json);
                return;
            }
            // ── 策略回测 ──
            if (strategy != null || latest) {
                if (latest) {
                    String json = get("/backtest/latest");
                    if (json == null) return;
                    var m = extractObj(json, "metrics");
                    println(BOLD + "━━━ 最近策略回测 ━━━" + RESET);
                    println("策略: " + extractStr(json, "strategyId"));
                    println("总收益: " + pct(extractStr(m, "totalReturn")));
                    println("基准:   " + pct(extractStr(m, "benchmarkReturn")));
                    println("超额:   " + pct(extractStr(m, "alpha")));
                    println("夏普:   " + extractStr(m, "sharpe"));
                    println("Sortino:" + extractStr(m, "sortino"));
                    println("最大回撤:" + pct(extractStr(m, "maxDrawdown"), true));
                    println("胜率:   " + pct(extractStr(m, "winRate")));
                    println("交易:   " + extractStr(m, "totalTrades"));
                    return;
                }
                String q = "?strategy=" + strategy + "&topN=" + topN
                    + "&timing5=" + timing5 + "&timing3=" + timing3 + "&timing1=" + timing1;
                // 修复：后端强制要求 start 参数，旧实现不传 -f 时缺省 → 恒 400。
                // 缺省 3 年前（与 pc-* 系列 help 一致）
                if (from != null) q += "&start=" + from;
                else q += "&start=" + java.time.LocalDate.now().minusYears(3);
                if (to != null) q += "&end=" + to;
                println("策略回测 " + strategy + " topN=" + topN + " ...");
                String json = get("/backtest/run" + q, "POST");
                if (json == null) return;
                String runId = extractStr(json, "runId");
                println("已启动 runId=" + runId + "，等待完成...");

                // 优先 SSE 订阅等待终态（零延迟; 完成/失败事件驱动）;
                // 后端无事件（旧构建）或断流/超时 → 回退每秒轮询
                int sseState = waitBacktestSse(runId);  // 1=完成 2=失败 0=回退轮询
                if (sseState == 1) {
                    json = get("/backtest/results/" + runId);
                    if (json == null) return;
                    printBacktestResult(json);
                    return;
                }
                if (sseState == 2) return;

                // ── 回退: 轮询进度 ──
                String lastDate = "";
                while (true) {
                    try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
                    json = get("/backtest/progress?runId=" + runId);
                    if (json == null) break;
                    boolean running = "true".equals(extractStr(json, "running"));
                    if (!running) break;
                    String date = extractStr(json, "date");
                    String cur = extractStr(json, "currentDay");
                    String total = extractStr(json, "totalDays");
                    if (!date.equals(lastDate)) {
                        lastDate = date;
                        System.out.print("\r  回测中  " + date + "  (" + cur + "/" + total + ")  ");
                    }
                }

                System.out.println(); // 换行退出进度覆盖
                // 检查是否有错误
                var errDate = extractStr(json, "date");
                if (errDate != null && errDate.startsWith("ERROR:")) {
                    println(RED + "回测失败: " + errDate.substring(6).trim() + RESET);
                    return;
                }
                // 按 runId 取结果
                json = get("/backtest/results/" + runId);
                if (json == null) return;
                printBacktestResult(json);
                return;
            }
            // ── 原有回测 ──
            if (param == null) { err("需要参数: CODE/MARKET 或 --strategy"); return; }
            String q = "";
            if (from != null) q += (q.isEmpty() ? "" : "&") + "from=" + from;
            if (to != null) q += (q.isEmpty() ? "" : "&") + "to=" + to;
            if (!q.isEmpty()) q = "?" + q;
            if (batch) {
                String path = csv ? "/backtest/batch/" + param + "/csv" : "/backtest/batch/" + param;
                if (!q.isEmpty() && csv) path += q;
                else if (!q.isEmpty()) path += q;
                String json = get(path + (q.isEmpty() ? "" : path.contains("?") ? "" : q));
                if (json == null) return;
                if (csv) { println(json); return; }
                var results = extractArray(json, "results");
                println(BOLD + "━━━ 批量回测 " + param + " ━━━" + RESET);
                println("期间:      " + extractStr(json, "from") + " → " + extractStr(json, "to"));
                println("股票数:    " + extractStr(json, "stocks"));
                println("总次数:    " + extractStr(json, "totalRuns"));
                println("总胜率:    " + extractStr(json, "overallWinRate"));
                println("总收益:    " + extractStr(json, "overallReturn") + "\n");
                for (String r : results)
                    println("  " + extractStr(r, "code") + "  " + extractStr(r, "decision")
                        + "  " + extractStr(r, "winRate") + "  " + extractStr(r, "avgReturn"));
            } else {
                String json = get("/backtest/" + param + q);
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(BOLD + "━━━ 回测 " + param + " ━━━" + RESET);
                println("期间:   " + extractStr(json, "from") + " → " + extractStr(json, "to"));
                println("诊断:   " + extractStr(json, "decision") + " (" + extractStr(json, "confidence") + "%)");
                println("总次数: " + extractStr(json, "totalRuns"));
                println("胜率:   " + extractStr(json, "winRate"));
                println("收益:   " + extractStr(json, "avgReturn"));
            }
        }

        /** 显示回测结果（兼容 /backtest/latest 和 H2 存储两种格式）。 */
        private static void printBacktestResult(String json) {
            var m = extractObj(json, "metrics");
            boolean hasMetrics = !"{}".equals(m);
            var tr = hasMetrics ? extractStr(m, "totalReturn") : extractStr(json, "totalReturn");
            var br = hasMetrics ? extractStr(m, "benchmarkReturn") : extractStr(json, "benchmarkReturn");
            var al = hasMetrics ? extractStr(m, "alpha") : extractStr(json, "alpha");
            var sh = hasMetrics ? extractStr(m, "sharpe") : extractStr(json, "sharpe");
            var so = hasMetrics ? extractStr(m, "sortino") : extractStr(json, "sortino");
            var ca = hasMetrics ? extractStr(m, "calmar") : extractStr(json, "calmar");
            var dd = hasMetrics ? extractStr(m, "maxDrawdown") : extractStr(json, "maxDrawdown");
            var wr = hasMetrics ? extractStr(m, "winRate") : extractStr(json, "winRate");
            var tt = hasMetrics ? extractStr(m, "totalTrades") : extractStr(json, "totalTrades");
            var tp = hasMetrics ? extractStr(m, "totalPeriods") : extractStr(json, "totalPeriods");
            System.out.println(GREEN + "━━━ 回测结果 ━━━" + RESET);
            System.out.println("总收益: " + pct(tr) + "  基准: " + pct(br));
            System.out.println("超额:   " + pct(al) + "  夏普: " + sh);
            System.out.println("Sortino:" + so + "  Calmar:" + ca);
            System.out.println("最大回撤:" + pct(dd, true) + "  胜率: " + pct(wr));
            System.out.println("交易:   " + tt + "  周期: " + tp);

            var records = extractArray(json, "records");
            if (records.isEmpty()) {
                String rj = extractStr(json, "recordsJson");
                if (rj != null && !rj.isBlank() && !"null".equals(rj)) {
                    records = extractArray(rj, null);
                }
            }
            if (!records.isEmpty()) {
                System.out.println();
                System.out.println(BOLD + "── 仓位变动 ──" + RESET);
                for (String rec : records) {
                    String date = extractStr(rec, "date");
                    var orders = extractArray(rec, "orders");
                    if (orders.isEmpty()) continue;
                    for (String o : orders) {
                        String type = extractStr(o, "type");
                        String code = extractStr(o, "code");
                        String name = extractStr(o, "name");
                        String shares = extractStr(o, "shares");
                        String price = extractStr(o, "price");
                        String reason = extractStr(o, "reason");
                        String label = switch (type) {
                            case "ENTER" -> GREEN + "买" + RESET;
                            case "EXIT"  -> RED + "卖" + RESET;
                            case "ADJUST" -> YELLOW + "加仓" + RESET;
                            default -> type;
                        };
                        if (price != null && !price.isBlank() && !"0.0".equals(price)
                            && shares != null && !shares.isBlank()) {
                            double p = 0;
                            try { p = Double.parseDouble(price); } catch (NumberFormatException ignored) {}
                            System.out.printf("  %s  %s  %s %s  %s股@%.2f  %s%n",
                                date, label, code, name != null ? name : "", shares, p, reason);
                        } else if ("EXIT".equals(type)) {
                            System.out.printf("  %s  %s  %s %s  %s%n",
                                date, label, code, name != null ? name : "", reason);
                        } else if (price != null && !price.isBlank() && !"0.0".equals(price)) {
                            double p = 0;
                            try { p = Double.parseDouble(price); } catch (NumberFormatException ignored) {}
                            System.out.printf("  %s  %s  %s %s  %s股@%.2f  %s%n",
                                date, label, code, name != null ? name : "", shares != null ? shares : "?", p, reason);
                        } else {
                            System.out.printf("  %s  %s  %s %s  %s股  %s%n",
                                date, label, code, name != null ? name : "", shares != null ? shares : "?", reason);
                        }
                    }
                }
            }

            // 交易明细（每笔平仓：进出场价/盈亏/持仓天数）
            var trades = extractArray(json, "trades");
            if (!trades.isEmpty()) {
                System.out.println();
                System.out.println(BOLD + "── 交易明细 ──" + RESET);
                System.out.printf("  %-10s %-7s %-8s %-10s %8s %8s %8s %10s %8s %6s%n",
                    "日期", "代码", "名称", "方向", "股数", "入场价", "出场价", "盈亏", "盈亏%", "天数");
                double sum = 0;
                for (String t : trades) {
                    String pnlStr = extractStr(t, "pnl");
                    double pnl = 0;
                    try { pnl = Double.parseDouble(pnlStr); } catch (NumberFormatException ignored) {}
                    sum += pnl;
                    System.out.printf("  %-10s %-7s %-8s %-10s %8s %8s %8s %10s %8s %6s%n",
                        extractStr(t, "date"), extractStr(t, "code"), extractStr(t, "name"),
                        extractStr(t, "exitReason"), extractStr(t, "shares"),
                        extractStr(t, "entryPrice"), extractStr(t, "exitPrice"),
                        (pnl >= 0 ? "+" : "") + pnlStr, extractStr(t, "pnlPct") + "%",
                        extractStr(t, "holdingDays"));
                }
                System.out.printf("  合计盈亏: %s%.2f%n", sum >= 0 ? "+" : "", sum);
            }
        }
    }

    /** 策略插件自检 — fa strategy check [--full]。 */    @Command(name = "strategy", description = "策略插件自检",
             subcommands = {StrategyCheck.class})
    static class Strategy implements Runnable {
        @Override public void run() { new StrategyCheck().run(); }
    }

    @Command(name = "check", description = "策略插件自检", mixinStandardHelpOptions = true)
    static class StrategyCheck implements Runnable {
        @CommandLine.Option(names = {"-f", "--full"}, description = "完整自检（强制重跑，分钟级）")
        boolean full;
        @Override public void run() {
            String json = get("/strategy/health" + (full ? "?mode=full" : ""));
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            String mode = extractStr(json, "mode");
            println(CYAN + BOLD + "━━━ 策略自检 (" + mode + ") ━━━" + RESET);
            String disabled = extractArrayStr(json, "disabled");
            if (!disabled.isEmpty() && !disabled.equals("[]")) {
                println(RED + "已禁用: " + disabled + RESET);
            }
            String strategiesStr = between(json, "\"strategies\":{", "}}");
            for (String s : strategiesStr.split("\\},\"") ) {
                if (s.isBlank()) continue;
                String id = s.substring(0, s.indexOf("\":{"));
                String status = between(s, "\"status\":\"", "\"");
                String warns = between(s, "\"warnings\":[", "]");
                String errors = between(s, "\"errors\":[", "]");
                String color = "ok".equals(status) ? GREEN : "warning".equals(status) ? YELLOW : RED;
                println("  " + id + "  " + color + status + RESET);
                if (!warns.isEmpty() && !warns.equals("[]")) println(YELLOW + "    警告: " + warns + RESET);
                if (!errors.isEmpty() && !errors.equals("[]")) println(RED + "    错误: " + errors + RESET);
            }
        }
    }

    @Command(name = "pc-factor", aliases = "pcf", description = "只算策略因子（不含技术指标）")
    static class PcFactor implements Runnable {
        @CommandLine.Option(names = {"-f", "--from"}, description = "开始日期 YYYY-MM-DD (默认 3年前)")
        String from;
        @CommandLine.Option(names = {"-t", "--to"}, description = "结束日期 YYYY-MM-DD (默认 今天)")
        String to;
        @CommandLine.Option(names = {"--no-wait"}, description = "提交后不等待完成，立即返回")
        boolean noWait;
        @Override public void run() {
            String q = buildQuery(from, to);
            println("启动策略因子预计算...");
            String json = get("/precompute/factor" + q, "POST");
            if (json == null) return;
            println(GREEN + "已启动" + RESET + " 范围: " + extractStr(json, "from") + " → " + extractStr(json, "to"));
            if (noWait) return;
            pollUntilDone("策略因子");
        }
    }

    @Command(name = "pc-tech", aliases = "pct", description = "只算技术指标（MACD/RSI/KDJ/Bollinger）")
    static class PcTech implements Runnable {
        @CommandLine.Option(names = {"-f", "--from"}, description = "开始日期 YYYY-MM-DD (默认 3年前)")
        String from;
        @CommandLine.Option(names = {"-t", "--to"}, description = "结束日期 YYYY-MM-DD (默认 今天)")
        String to;
        @CommandLine.Option(names = {"--no-wait"}, description = "提交后不等待完成，立即返回")
        boolean noWait;
        @Override public void run() {
            String q = buildQuery(from, to);
            println("启动技术指标预计算...");
            String json = get("/precompute/tech" + q, "POST");
            if (json == null) return;
            println(GREEN + "已启动" + RESET + " 范围: " + extractStr(json, "from") + " → " + extractStr(json, "to"));
            if (noWait) return;
            pollTechDone("技术指标");
        }
    }

    @Command(name = "pc-ready", aliases = "pcrd", description = "检查预计算数据就绪状态")
    static class PcReady implements Runnable {
        @CommandLine.Option(names = {"-f", "--from"}, description = "开始日期 YYYY-MM-DD (默认 1年前)")
        String from;
        @CommandLine.Option(names = {"-t", "--to"}, description = "结束日期 YYYY-MM-DD (默认 今天)")
        String to;
        @Override public void run() {
            String q = buildQuery(from, to);
            String json = get("/precompute/readiness" + q);
            if (json == null) return;
            println(BOLD + "━━━ 数据就绪检查 ━━━" + RESET);
            boolean ready = "true".equals(extractStr(json, "ready"));
            println("总体状态: " + (ready ? GREEN + "就绪" : RED + "未就绪") + RESET);
            var issues = extractArray(json, "issues");
            if (!issues.isEmpty()) {
                println(YELLOW + "\n问题:" + RESET);
                for (String issue : issues) {
                    println("  ⚠ " + issue);
                }
            }
        }
    }

    @Command(name = "pc-status", aliases = "pcs", description = "查看预计算覆盖状态")
    static class PcStatus implements Runnable {
        @Override public void run() {
            String json = get("/precompute/status");
            if (json == null) return;
            println(GREEN + "━━━ 预计算状态 ━━━" + RESET);
            if ("true".equals(extractStr(json, "running")))
                println(YELLOW + "运行中: " + extractStr(json, "doneStocks") + "/" + extractStr(json, "totalStocks")
                    + " (" + extractStr(json, "progressPct") + "%)" + RESET);
            println("最早日期: " + extractStr(json, "earliestDate"));
            println("最晚日期: " + extractStr(json, "latestDate"));
            println("交易天数: " + extractStr(json, "tradingDays"));
            println("因子行数: " + extractStr(json, "totalFactorRows"));
        }
    }

    @Command(name = "pc-reset", aliases = "pcr", description = "清空预计算数据")
    static class PcReset implements Runnable {
        @CommandLine.Option(names = {"-f", "--factor"}, description = "清空策略因子")
        boolean factor;
        @CommandLine.Option(names = {"-t", "--tech"}, description = "清空技术指标（策略因子保留）")
        boolean tech;
        @Override public void run() {
            if (tech) {
                println("清空技术指标...");
                String json = get("/precompute/reset/tech", "POST");
                if (json == null) return;
                println(GREEN + "技术指标已清空" + RESET);
                return;
            }
            println("清空全部预计算数据...");
            String json = get("/precompute/reset", "POST");
            if (json == null) return;
            println(GREEN + "已清空" + RESET);
            if (factor) println("--factor 即全清（策略因子和技术指标同表）");
        }
    }

    private static String buildQuery(String from, String to) {
        String q = "";
        if (from != null) q += "?from=" + from;
        if (to != null) q += (q.isEmpty() ? "?" : "&") + "to=" + to;
        return q;
    }

    private static void pollTechDone(String label) {
        int lastPct = -1;
        while (true) {
            try { Thread.sleep(2000); } catch (InterruptedException e) { break; }
            String json = get("/precompute/tech-status");
            if (json == null) break;
            if (!"true".equals(extractStr(json, "running"))) {
                System.out.println();
                println(GREEN + label + " 完成" + RESET);
                return;
            }
            int curPct = parseInt(extractStr(json, "progressPct"), 0);
            if (curPct != lastPct) {
                lastPct = curPct;
                System.out.print("\r" + String.format("%-55s", label + "  " + curPct + "%"));
            }
        }
    }

    private static void pollUntilDone(String label) {
        String lastPhase = "";
        int lastPct = -1;
        while (true) {
            try { Thread.sleep(2000); } catch (InterruptedException e) { break; }
            String json = get("/precompute/status");
            if (json == null) break;
            if (!"true".equals(extractStr(json, "running"))) {
                System.out.println();
                println(GREEN + label + " 完成" + RESET +
                    "  交易日: " + extractStr(json, "tradingDays") +
                    "  因子行: " + extractStr(json, "totalFactorRows"));
                return;
            }
            String phase = extractStr(json, "phase");
            int curPct = parseInt(extractStr(json, "progressPct"), 0);
            String done = extractStr(json, "doneStocks");
            String total = extractStr(json, "totalStocks");

            boolean phaseChanged = !phase.equals(lastPhase);
            boolean pctChanged = curPct != lastPct;
            if (!phaseChanged && !pctChanged) continue;

            lastPhase = phase;
            lastPct = curPct;
            String phaseLabel = switch (phase) {
                case "market-ctx" -> "市场上下文";
                case "factors"  -> "计算因子";
                case "writing"  -> "写入数据库";
                default -> label;
            };
            if ("factors".equals(phase)) {
                if (phaseChanged) System.out.println();
                System.out.print("\r" + String.format("%-55s", phaseLabel + "  " + done + "/" + total + " (" + curPct + "%)"));
            } else {
                System.out.println(phaseLabel + "  " + curPct + "%");
            }
        }
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return def; }
    }

    // ── 运维与系统 ──────────────────────────────────────────────
    @Command(name = "status", description = "服务状态（综合）")
    static class Status implements Runnable {
        @CommandLine.Option(names = {"-a", "--all"}, description = "显示完整系统健康状态")
        boolean all;
        @Override public void run() {
            if (all) {
                String json = get("/health/all");
                if (json == null) { println(RED + "服务不可用" + RESET); return; }
                println(BOLD + "━━━ 系统综合健康 ━━━" + RESET);
                var checks = extractArray(json, "checks");
                if (!checks.isEmpty()) {
                    for (String c : checks) {
                        String name = extractStr(c, "name");
                        String status = extractStr(c, "status");
                        String color = "ok".equals(status) ? GREEN : RED;
                        println("  " + color + name + ": " + status + RESET);
                    }
                } else {
                    for (var entry : extractFields(json).entrySet())
                        println("  " + entry.getKey() + ": " + entry.getValue());
                }
                return;
            }
            String json = get("/analysis/health", "GET", 5000);
            if (json == null) { println(RED + "服务不可用" + RESET); return; }
            String analysis = attr(json, "analysis"), llm = attr(json, "llm");
            println(BOLD + "━━━ 服务状态 ━━━" + RESET);
            println("分析引擎: " + ("ready".equals(analysis) ? GREEN : RED) + analysis + RESET);
            println("LLM:      " + llm);
        }
    }

    @Command(name = "metrics", description = "系统指标")
    static class Metrics implements Runnable {
        @Override public void run() {
            var m = ApiClient.metrics();
            if (m == null) { println(RED + "查询失败" + RESET); return; }
            println(BOLD + "━━━ 系统指标 ━━━" + RESET);
            println("诊断: " + m.diagnosisTotal() + " 次 (成功 " + m.diagnosisSuccess()
                + " / 失败 " + m.diagnosisFailed() + ")");
            println("LLM tokens: " + m.tokensUsed() + "  估算费用: " + m.estimatedCost());
        }
    }

    @Command(name = "scheduler", description = "调度任务状态，--run 立即触发")
    static class Scheduler implements Runnable {
        @CommandLine.Option(names = {"--run"}, description = "立即触发指定任务: collect|batch|reflect")
        String runTask;
        @Override public void run() {
            if (runTask != null) {
                String json = ApiClient.post("/scheduler/" + runTask + "/run");
                if (json == null) return;
                println(extractStr(json, "status") + " — " + extractStr(json, "durationMs") + "ms");
                if (!"ok".equals(extractStr(json, "status")))
                    println(YELLOW + extractStr(json, "reason") + RESET);
                return;
            }
            var s = ApiClient.scheduler();
            println(BOLD + "━━━ 调度器 " + (s.running() ? GREEN + "运行中" + RESET : RED + "已停止" + RESET) + " ━━━" + RESET);
            if (s.tasks().isEmpty()) { println(YELLOW + "无注册任务" + RESET); return; }
            for (var t : s.tasks()) {
                String next = t.nextRun();
                String last = t.lastRan() != null && !t.lastRan().isEmpty()
                    ? t.lastRan().replace("T", " ").substring(0, 19) : "—";
                String dur = t.lastDurationMs() > 0
                    ? (t.lastDurationMs() >= 1000
                        ? String.format("%.1fs", t.lastDurationMs() / 1000.0)
                        : t.lastDurationMs() + "ms")
                    : "—";
                String status = t.lastRan() == null || t.lastRan().isEmpty() ? "" :
                    (t.lastOk() ? GREEN + "✓" + RESET : RED + "✗" + RESET);
                String nextDisp = next != null && next.length() >= 19
                    ? next.replace("T", " ").substring(0, 19) : (next != null ? next : "—");
                println(String.format("  %-10s %-14s next:%s  last:%s %-6s %s",
                    t.id(), t.cron(), nextDisp, last, dur, status));
            }
        }
    }

    @Command(name = "dag", description = "DAG 拓扑")
    static class Dag implements Runnable {
        @Override public void run() {
            String json = get("/dag");
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            // 后端返回 PlantUML 纯文本（修复：旧实现按 {light,medium,full} JSON 解析 → 恒空）
            println(json);
        }
    }

    @Command(name = "datafeed", aliases = "df", description = "DataFeed 适配器状态")
    static class DataFeed implements Runnable {
        @CommandLine.Option(names = {"-d", "--detail"}, description = "显示逐适配器健康状态")
        boolean detail;
        @Override public void run() {
            String path = detail ? "/datafeed?detail=adapters" : "/datafeed";
            String json = get(path);
            if (json == null) return;
            println(BOLD + "━━━ DataFeed ━━━" + RESET);
            println("适配器数: " + extractStr(json, "adapterCount"));
            println("市场:     " + extractStr(json, "markets"));
            if (detail) {
                // 后端返回 {adapterName: {enabled, topics, markets, failures}}（map 而非数组）
                var root = com.jujin.freeway.commons.json.JsonUtils.parseObject(json);
                if (root != null && !root.isEmpty()) {
                    println(BOLD + "适配器详情:" + RESET);
                    for (String name : new java.util.TreeSet<>(root.keySet())) {
                        var a = root.getObject(name);
                        if (a == null) continue;
                        String status = a.getBoolean("enabled") != null && a.getBoolean("enabled") ? "enabled" : "disabled";
                        String color = "DOWN".equals(status) ? RED : "ok".equals(status) ? GREEN : YELLOW;
                        println("  " + color + name + " [" + status + "]" + RESET);
                    }
                }
            }
        }
    }

    @Command(name = "collect", description = "触发数据采集")
    static class Collect implements Runnable {
        @CommandLine.Option(names = {"-c", "--code"}, description = "单只股票代码")
        String code;
        @CommandLine.Option(names = {"--backfill"}, description = "启动全量数据预拉取")
        boolean backfill;
        @CommandLine.Option(names = {"--phases"}, description = "预拉取阶段: stock_info,kline_daily,fundamentals,news,fundflow (默认全部)")
        String phases;
        @CommandLine.Option(names = {"--codes"}, description = "限定股票列表，逗号分隔")
        String stockCodes;
        @CommandLine.Option(names = {"--since"}, description = "回填起始日期 (yyyy-MM-dd)，已有覆盖则跳过")
        String since;
        @CommandLine.Option(names = {"--backfill-status"}, description = "查看预拉取进度")
        boolean backfillStatus;
        @Override public void run() {
            if (backfillStatus) {
                String json = get("/data/backfill/progress");
                if (json == null) return;
                println(BOLD + "━━━ 预拉取进度 ━━━" + RESET);
                println("状态: " + extractStr(json, "status") + "  |  运行中: " + extractStr(json, "running"));
                // 打印各阶段进度（JSON 块）
                int idx = json.indexOf("\"phases\":");
                if (idx > 0) {
                    String rest = json.substring(idx + 9);
                    int brace = 0;
                    StringBuilder phaseBlock = new StringBuilder();
                    for (int i = 0; i < rest.length(); i++) {
                        char c = rest.charAt(i);
                        if (c == '{') brace++;
                        if (brace > 0) {
                            phaseBlock.append(c);
                            if (c == '}') {
                                brace--;
                                if (brace == 0) break;
                            }
                        }
                    }
                    println("阶段详情: " + phaseBlock);
                }
                return;
            }
            if (backfill) {
                var q = new StringBuilder();
                if (phases != null) q.append("?phases=").append(phases);
                if (stockCodes != null) q.append(q.length() > 0 ? "&" : "?").append("codes=").append(stockCodes);
                if (since != null) q.append(q.length() > 0 ? "&" : "?").append("since=").append(since);
                String json = get("/data/backfill" + q.toString(), "POST");
                if (json == null) return;
                println(GREEN + "预拉取已启动" + RESET);
                println("状态: " + extractStr(json, "status"));
                return;
            }
            String q = code != null ? "?code=" + code : "";
            String json = get("/data/collect" + q, "POST");
            if (json == null) return;
            println(GREEN + "采集完成: " + extractStr(json, "collected") + " 条" + RESET);
        }
    }

    @Command(name = "profile", description = "用户画像管理",
             subcommands = {Profile.Get.class, Profile.Update.class,
                            Profile.GuidanceStart.class, Profile.GuidanceAnswer.class,
                            Profile.GuidanceConfirm.class})
    static class Profile implements Runnable {
        @Override public void run() { CommandLine.usage(this, System.out); }

        @Command(name = "get", aliases = "g", description = "查看画像")
        static class Get implements Runnable {
            @CommandLine.Option(names = {"-u", "--user"}, description = "用户 ID")
            String userId = "default";
            @Override public void run() {
                String json = get("/profile?userId=" + encode(userId));
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                // 契约对齐：InvestorProfile 字段是 style/riskTolerance/horizon/
                // totalCapital/maxSinglePosition — 旧版打印的 name/riskLevel/description 不存在。
                println(BOLD + "━━━ 用户画像 (" + userId + ") ━━━" + RESET);
                println("投资风格:    " + attr(json, "style"));
                println("风险承受:    " + attr(json, "riskTolerance"));
                println("投资期限:    " + attr(json, "horizon"));
                println("总资金(万):   " + attr(json, "totalCapital"));
                println("单仓上限(%): " + attr(json, "maxSinglePosition"));
            }
        }

        @Command(name = "update", aliases = "u", description = "更新画像（读-改-写全量提交）")
        static class Update implements Runnable {
            @CommandLine.Option(names = {"-u", "--user"}, description = "用户 ID")
            String userId = "default";
            @CommandLine.Option(names = {"-s", "--style"}, description = "VALUE/MOMENTUM/GARP/QUANT")
            String style;
            @CommandLine.Option(names = {"-r", "--risk"}, description = "风险承受 CONSERVATIVE|BALANCED|AGGRESSIVE")
            String risk;
            @CommandLine.Option(names = {"-H", "--horizon"}, description = "期限 SHORT_TERM|MEDIUM_TERM|LONG_TERM")
            String horizon;
            @CommandLine.Option(names = {"--capital"}, description = "总资金（万）")
            String capital;
            @CommandLine.Option(names = {"--maxpos"}, description = "单仓上限（%）")
            String maxPos;
            @Override public void run() {
                if (style == null && risk == null && horizon == null && capital == null && maxPos == null) {
                    println(YELLOW + "至少指定一个更新项" + RESET); return;
                }
                // 服务端 PUT 要求完整画像 JSON body（旧 query 形态恒 400）——
                // 先 GET 现值做读-改-写，404/缺字段回落到服务端默认。
                String cur = get("/profile?userId=" + encode(userId));
                boolean has = cur != null && !cur.contains("\"error\"");
                String body = "{\"userId\":\"" + userId
                    + "\",\"riskTolerance\":\"" + pick(risk, has ? attr(cur, "riskTolerance") : null, "CONSERVATIVE")
                    + "\",\"horizon\":\"" + pick(horizon, has ? attr(cur, "horizon") : null, "LONG_TERM")
                    + "\",\"style\":\"" + pick(style, has ? attr(cur, "style") : null, "VALUE")
                    + "\",\"totalCapital\":" + pick(capital, has ? attr(cur, "totalCapital") : null, "100")
                    + ",\"maxSinglePosition\":" + pick(maxPos, has ? attr(cur, "maxSinglePosition") : null, "20")
                    + "}";
                String json = sendJson("/profile", "PUT", body);
                if (json == null) return;
                println(GREEN + "画像已更新: " + userId + RESET);
            }
            private static String pick(String v, String cur, String def) {
                if (v != null && !v.isBlank()) return v;
                if (cur != null && !cur.isBlank()) return cur;
                return def;
            }
        }

        @Command(name = "guidance-start", aliases = "gs", description = "开始画像引导")
        static class GuidanceStart implements Runnable {
            @CommandLine.Option(names = {"-u", "--user"}, description = "用户 ID")
            String userId = "default";
            @Override public void run() {
                // 服务端按 body.userId 键会话（旧 ?sessionId 形态恒 400/会话已过期）
                String json = sendJson("/profile/guidance/start", "POST",
                    "{\"userId\":\"" + userId + "\"}");
                if (json == null) return;
                printGuidance(json);
            }
        }

        @Command(name = "guidance-answer", aliases = "ga", description = "回答引导问题")
        static class GuidanceAnswer implements Runnable {
            @CommandLine.Parameters(paramLabel = "ANSWER") String answer;
            @CommandLine.Option(names = {"-u", "--user"}, description = "用户 ID")
            String userId = "default";
            @Override public void run() {
                String json = sendJson("/profile/guidance/answer", "POST",
                    "{\"userId\":\"" + userId + "\",\"answer\":\"" + escapeJsonStr(answer) + "\"}");
                if (json == null) return;
                printGuidance(json);
            }
        }

        @Command(name = "guidance-confirm", aliases = "gc", description = "确认画像")
        static class GuidanceConfirm implements Runnable {
            @CommandLine.Option(names = {"-u", "--user"}, description = "用户 ID")
            String userId = "default";
            @Override public void run() {
                String json = sendJson("/profile/guidance/confirm", "POST",
                    "{\"userId\":\"" + userId + "\"}");
                if (json == null) return;
                printGuidance(json);
            }
        }

        /** 统一渲染 GuidanceResponse（type 判别：QUESTION/INPUT_REQUIRED/CLARIFICATION/CONFIRMATION/COMPLETE/EXISTING_PROFILE/ERROR）。 */
        private static void printGuidance(String json) {
            String type = attr(json, "type");
            if ("ERROR".equals(type)) { println(RED + "引导错误: " + attr(json, "message") + RESET); return; }
            String q = attr(json, "question");
            if (!q.isEmpty()) println(BOLD + "问题: " + RESET + q);
            String options = attr(json, "options");
            if (!options.isEmpty() && !options.equals("[]")) println("选项: " + options);
            String msg = attr(json, "message");
            if (!msg.isEmpty()) println(msg);
            String progress = attr(json, "progress");
            if (!progress.isEmpty()) println("进度: " + progress);
            if ("COMPLETE".equals(type) || "CONFIRMATION".equals(type) || "EXISTING_PROFILE".equals(type)) {
                String prof = extractObj(json, "profile");
                if (!prof.isEmpty()) {
                    println(GREEN + "画像: " + RESET + "风格=" + attr(prof, "style")
                        + "  风险=" + attr(prof, "riskTolerance")
                        + "  期限=" + attr(prof, "horizon"));
                }
            }
        }
    }

    @Command(name = "data", description = "数据统计信息",
             subcommands = {Data.Stats.class, Data.Freshness.class})
    static class Data implements Runnable {
        @Override public void run() { CommandLine.usage(this, System.out); }

        @Command(name = "stats", aliases = "s", description = "采集统计")
        static class Stats implements Runnable {
            @Override public void run() {
                String json = get("/data/stats");
                if (json == null) return;
                println(BOLD + "━━━ K线统计 ━━━" + RESET);
                println("股票:     " + extractStr(json, "code"));
                println("K线条数:  " + extractStr(json, "bars"));
                println("存储路径: " + extractStr(json, "storePath"));
            }
        }

        @Command(name = "freshness", aliases = "f", description = "数据新鲜度")
        static class Freshness implements Runnable {
            @CommandLine.Option(names = {"-c", "--code"}, description = "股票代码")
            String code;
            @Override public void run() {
                String q = code != null ? "?code=" + code : "";
                String json = get("/data/freshness" + q);
                if (json == null) return;
                println(BOLD + "━━━ 数据新鲜度 ━━━" + RESET);
                println("股票:     " + extractStr(json, "code"));
                println("新鲜:     " + extractStr(json, "fresh"));
                println("最新K线:  " + extractStr(json, "latestKLine") + "  (今天: " + extractStr(json, "today") + ")");
            }
        }
    }
    // ── Shared diagnosis display ──────────────────────────────

    /** 分析师 role → 中文标签（兼容后端 role_ 前缀与裸名两种形态）。 */
    static String analystLabel(String role) {
        return switch (role) {
            case "role_market", "market" -> "技术面";
            case "role_fundamentals", "fundamentals" -> "基本面";
            case "role_sentiment", "sentiment" -> "情绪面";
            case "role_news", "news" -> "新闻";
            case "role_policy", "policy" -> "政策";
            case "role_lockup", "lockup" -> "解禁";
            case "role_hot_money", "hotmoney" -> "游资";
            case "catalyst" -> "催化剂";
            case "assumption" -> "预搜索";
            default -> role.startsWith("role_") ? role.substring(5) : role;
        };
    }

    static void displayDiagnosis(ApiClient.DiagResult r) {
        String color = r.decision().contains("SELL") || r.decision().contains("UNDERWEIGHT") ? RED
            : r.decision().contains("BUY") || r.decision().contains("OVERWEIGHT") ? GREEN : YELLOW;
        println(BOLD + "━━━ " + r.name() + " (" + r.code() + ") 诊股报告 ━━━" + RESET);
        println("日期:   " + r.date());
        println("决策:   " + color + BOLD + r.decision() + RESET
            + "  置信度 " + r.confidence() + "%  仓位 " + r.position() + "%");
        if (!r.analysts().isEmpty()) {
            println("\n" + BOLD + "── 分析师报告 ──" + RESET);
            for (var a : r.analysts()) {
                String s = a.sentiment();
                String sc = "bullish".equals(s) ? GREEN + "▲" + RESET :
                    "bearish".equals(s) ? RED + "▼" + RESET : YELLOW + "—" + RESET;
                println("  " + padCjk(analystLabel(a.role()), 8) + sc
                    + "  置信度 " + a.confidence() + "%");
                if (!a.summary().isBlank()) printWrapped(a.summary(), 80, "      ");
            }
        }
        println("\n" + BOLD + "── PM决策 ──" + RESET);
        printWrapped(r.reasoning(), 80, "  ");
        if (!r.investmentPlan().isBlank()) {
            println("\n" + BOLD + "── 投资计划 ──" + RESET);
            printWrapped(r.investmentPlan(), 80, "  ");
        }
        if (!r.tradingPlan().isBlank()) {
            println("\n" + BOLD + "── 交易计划 ──" + RESET);
            printWrapped(r.tradingPlan(), 80, "  ");
        }
        // 完整输出策略：辩论全文/风险辩论不截断
        if (!r.debateSummary().isBlank()) {
            println("\n" + BOLD + "── 多空辩论与裁决 ──" + RESET);
            printWrapped(r.debateSummary(), 80, "  ");
        }
        if (!r.riskDebateSummary().isBlank()) {
            println("\n" + BOLD + "── 风险辩论 ──" + RESET);
            printWrapped(r.riskDebateSummary(), 80, "  ");
        }
    }
    // ── Shared ─────────────────────────────────────────────

    static String get(String path) { return get(path, "GET", 180_000); }
    static String get(String path, String method) { return get(path, method, 180_000); }
    /** 带 JSON 体的写请求（画像 PUT / guidance POST 契约要 body，旧 noBody 形态恒 400）。 */
    static String sendJson(String path, String method, String jsonBody) {
        try {
            var publisher = HttpRequest.BodyPublishers.ofString(jsonBody);
            var req = HttpRequest.newBuilder().uri(URI.create(apiBase + path))
                .timeout(Duration.ofMillis(180_000))
                .header("Content-Type", "application/json");
            if ("PUT".equals(method)) req = req.PUT(publisher);
            else req = req.POST(publisher);
            var resp = HTTP.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400) {
                String body = resp.body();
                String err = attr(body, "error");
                if (err.isEmpty()) err = body;
                println(RED + "错误: HTTP " + resp.statusCode() + " — "
                    + (err.length() > 120 ? err.substring(0, 120) + "..." : err) + RESET);
                return null;
            }
            return resp.body();
        } catch (ConnectException e) {
            println(RED + "无法连接: " + apiBase.replace("/api", "") + " — 后端未启动" + RESET);
            return null;
        } catch (Exception e) {
            println(RED + "错误: " + e.getMessage() + RESET);
            return null;
        }
    }

    static String get(String path, String method, int timeout) {
        try {
            var req = HttpRequest.newBuilder().uri(URI.create(apiBase + path))
                .timeout(Duration.ofMillis(timeout));
            if ("POST".equals(method)) req = req.POST(HttpRequest.BodyPublishers.noBody());
            else if ("PUT".equals(method)) req = req.PUT(HttpRequest.BodyPublishers.noBody());
            else if ("DELETE".equals(method)) req = req.DELETE();
            else req = req.GET();
            var resp = HTTP.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 503) {
                println(YELLOW + "服务不可用: LLM 未配置" + RESET); return null;
            }
            if (resp.statusCode() >= 400) {
                String body = resp.body();
                String err = attr(body, "error");
                if (err.isEmpty()) err = body;
                println(RED + "错误: HTTP " + resp.statusCode() + " — " + (err.length() > 100 ? err.substring(0, 100) + "..." : err) + RESET);
                return null;
            }
            return resp.body();
        } catch (ConnectException e) {
            println(RED + "无法连接: " + apiBase.replace("/api","") + " — 后端未启动" + RESET);
            return null;
        } catch (Exception e) {
            println(RED + "错误: " + e.getMessage() + RESET);
            return null;
        }
    }

    /**
     * 通过 SSE 等待回测终态（按 runId 过滤事件）— 流传输经 ApiClient，渲染留在此处。
     *
     * <p>返回: 1=完成(已收到 completed) 2=失败(已打印错误) 0=需回退轮询
     * （后端无事件/断流/60s 未见本回测 started/超时）。
     */
    static int waitBacktestSse(String runId) {
        try (var in = ApiClient.openEventsStream()) {
            if (in == null) return 0;
            var r = new java.io.BufferedReader(new java.io.InputStreamReader(in));
            long deadline = System.currentTimeMillis() + 60_000;  // 未见 started 的等待上限
            StringBuilder frame = null;
            String line;
            while (System.currentTimeMillis() < deadline && (line = r.readLine()) != null) {
                if (line.isEmpty()) {  // 空行 = 帧结束
                    if (frame != null) {
                        int st = handleSseFrame(frame.toString(), runId);
                        // 本回测 started → 正常等待（最长 2h — 多策略/长周期回测可超 10 分钟）
                        if (st == 3) deadline = System.currentTimeMillis() + 2 * 60 * 60 * 1000L;
                        if (st == 1 || st == 2) return st;
                        frame = null;
                    }
                } else if (line.startsWith("data: ")) {
                    if (frame == null) frame = new StringBuilder(line.substring(6));
                    else frame.append('\n').append(line.substring(6));
                }
            }
            return 0;  // 断流/超时 → 回退轮询
        } catch (Exception e) { return 0; }
    }

    /**
     * 处理一条 SSE data 帧（JSON）。返回: 1=完成 2=失败 3=本回测 started 0=继续。
     * 仅处理 backtest.* 且 runId 匹配的事件，其余忽略。
     */
    static int handleSseFrame(String json, String runId) {
        String type = extractStr(json, "type");
        if (type == null || !type.startsWith("backtest.")) return 0;
        if (!runId.equals(extractStr(json, "runId"))) return 0;  // 过滤其他回测
        switch (type) {
            case "backtest.started" -> { return 3; }
            case "backtest.progress" -> {
                System.out.print("\r  回测中  " + extractStr(json, "date")
                    + "  (" + extractStr(json, "currentDay") + "/" + extractStr(json, "totalDays") + ")  ");
                System.out.flush();
                return 0;
            }
            case "backtest.completed" -> {
                System.out.println();  // 换行退出进度覆盖
                return 1;
            }
            case "backtest.failed" -> {
                System.out.println();
                println(RED + "回测失败: " + extractStr(json, "error") + RESET);
                return 2;
            }
            default -> { return 0; }
        }
    }


    // ── Helpers ────────────────────────────────────────────

    static String attr(String json, String key) {
        if (json == null) return "";
        String q = "\"" + key + "\":\"";
        int i = json.indexOf(q);
        if (i >= 0) {
            i += q.length();
            int end = json.indexOf('"', i);
            return end > i ? json.substring(i, end) : "";
        }
        q = "\"" + key + "\":";
        i = json.indexOf(q);
        if (i >= 0) {
            i += q.length();
            String v = json.substring(i, Math.min(i + 20, json.length())).strip();
            if (v.startsWith("null")) return "";
            int end = indexOfToken(json, i);
            return end > i ? json.substring(i, end).strip() : "";
        }
        return "";
    }

    static String extractStr(String json, String key) { return attr(json, key); }
    /** 提取嵌套 JSON 对象（如 "metrics" → {"totalReturn":0.27,...}）。 */
    /** 最小 JSON 字符串转义（CLI 手拼 body 用；不引 data 模块依赖）。 */
    static String escapeJsonStr(String v) {
        if (v == null) return "";
        return v.replace("\\\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "\\r");
    }

    static String extractObj(String json, String key) {
        if (json == null) return "{}";
        int i = json.indexOf('"' + key + "\":");
        if (i < 0) return "{}";
        i += key.length() + 3; // skip past "key":
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
        if (i >= json.length() || json.charAt(i) != '{') return "{}";
        int depth = 1, start = i;
        i++;
        while (i < json.length() && depth > 0) {
            char c = json.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') depth--;
            i++;
        }
        return json.substring(start, i);
    }
    static String pct(String s) {
        return pct(s, false);
    }

    static String pct(String s, boolean negate) {
        if (s == null || s.isBlank()) return "—";
        try {
            double v = Double.parseDouble(s);
            if (negate) v = -v;
            return String.format("%+.2f%%", v * 100);
        }
        catch (NumberFormatException e) { return s; }
    }

    static Map<String, String> extractFields(String json) {
        var map = new LinkedHashMap<String, String>();
        String s = json;
        int idx = s.indexOf("\"date\"");
        if (idx >= 0) s = s.substring(idx + 7);
        idx = s.indexOf(",");
        if (idx < 0) return map;
        s = s.substring(idx + 1);
        // 支持数值与字符串值（健康端点返回 "running"/"ok" 等）
        var m = java.util.regex.Pattern.compile("\"([a-zA-Z0-9_]+)\":(\"[^\"]*\"|[0-9.\\-eE]+)").matcher(s);
        while (m.find()) {
            String v = m.group(2);
            map.put(m.group(1), v.startsWith("\"") && v.endsWith("\"") ? v.substring(1, v.length() - 1) : v);
        }
        return map;
    }

    static List<String> extractArray(String json, String key) {
        var list = new ArrayList<String>();
        if (json == null) return list;
        int i;
        if (key != null) {
            // 定位 "key" 后的 '['（容忍冒号后空白 — 历史缺陷：紧凑匹配 "key":[ 遇空白即失败）
            i = json.indexOf("\"" + key + "\"");
            if (i < 0) return list;
            i = json.indexOf(':', i);
            if (i < 0) return list;
            i++;
            while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
            if (i >= json.length() || json.charAt(i) != '[') return list;
        } else {
            i = json.indexOf('[');
            if (i < 0) return list;
        }
        i++;
        int depth = 0, start = -1;
        for (int j = i; j < json.length(); j++) {
            char c = json.charAt(j);
            if (c == '{') { if (depth == 0) start = j; depth++; }
            else if (c == '}') { depth--; if (depth == 0 && start >= 0) { list.add(json.substring(start, j + 1)); start = -1; } }
            else if (c == ']' && depth == 0) break;
        }
        return list;
    }

    static String extractArrayStr(String json, String key) {
        if (json == null) return "";
        String k = "\"" + key + "\":[";
        int i = json.indexOf(k);
        if (i < 0) return "";
        i += k.length();
        int end = json.indexOf(']', i);
        return end > i ? json.substring(i, end).replace("\"", "").strip() : "";
    }

    static int indexOfToken(String json, int start) {
        for (int j = start; j < json.length(); j++) {
            char c = json.charAt(j);
            if (c == ',' || c == '}' || c == ']' || Character.isWhitespace(c)) return j;
        }
        return json.length();
    }

    /**
     * 按终端显示宽度折行输出：CJK 等宽字符计 2 列，连续 ASCII
     * 字母/数字不拆断，ANSI 转义序列不计宽度。
     */
    static void printWrapped(String s, int width, String indent) {
        if (s == null || s.isBlank()) return;
        for (String para : s.split("\n")) {
            String text = para.strip();
            if (text.isEmpty()) continue;
            var out = new StringBuilder(indent);
            int w = indent.length();
            int i = 0, n = text.length();
            while (i < n) {
                char c = text.charAt(i);
                if (c == 0x1B) { // ANSI 转义序列：整体透传，不计宽
                    int j = i + 1;
                    while (j < n && "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ".indexOf(text.charAt(j)) < 0) j++;
                    j = Math.min(j + 1, n);
                    out.append(text, i, j);
                    i = j;
                    continue;
                }
                int j = isAsciiWord(c)
                    ? skipAsciiWord(text, i)   // 英文单词整体为一个原子
                    : skipKinsoku(text, i);    // CJK 逐字符可断，行首禁则标点跟随前字
                String atom = text.substring(i, j);
                int aw = displayWidth(atom);
                // 禁则标点不落行首——宁可让前一行溢出也不在它前面断行
                boolean noStartAtom = NO_LINE_START.indexOf(atom.charAt(0)) >= 0;
                if (w + aw > width && w > indent.length() && !noStartAtom) {
                    println(out.toString());
                    out = new StringBuilder(indent);
                    w = indent.length();
                }
                out.append(atom);
                w += aw;
                i = j;
            }
            println(out.toString());
        }
    }

    private static boolean isAsciiWord(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
            || (c >= '0' && c <= '9') || c == '-' || c == '.' || c == '%';
    }

    private static int skipAsciiWord(String s, int from) {
        int j = from;
        while (j < s.length() && isAsciiWord(s.charAt(j))) j++;
        return j;
    }

    /** 行首禁则标点（，。、；：？！等）不可开行——跟随前一字符组成原子。 */
    private static final String NO_LINE_START = "，。、；：？！）」』】〉》…·％”";
    private static final String NO_LINE_END = "（「『【〈《“";

    private static int skipKinsoku(String s, int from) {
        int j = from + 1;
        while (j < s.length() && NO_LINE_START.indexOf(s.charAt(j)) >= 0) j++;
        // 行尾禁则：开括号/开引号不落行尾——拉入后一字符
        if (j < s.length() && NO_LINE_END.indexOf(s.charAt(j - 1)) >= 0) j++;
        return j;
    }

    /** 终端显示列宽：CJK 区段计 2，其余计 1。 */
    static int displayWidth(String s) {
        int w = 0;
        for (int k = 0; k < s.length(); k++) {
            char c = s.charAt(k);
            boolean wide = (c >= 0x1100 && c <= 0x115F) || (c >= 0x2E80 && c <= 0xA4CF)
                || (c >= 0xAC00 && c <= 0xD7A3) || (c >= 0xF900 && c <= 0xFAFF)
                || (c >= 0xFE30 && c <= 0xFE6F) || (c >= 0xFF00 && c <= 0xFF60)
                || (c >= 0xFFE0 && c <= 0xFFE6);
            w += wide ? 2 : 1;
        }
        return w;
    }

    /** 按显示列宽右侧补空格，用于中英文混排对齐。 */
    static String padCjk(String s, int colWidth) {
        int pad = colWidth - displayWidth(s);
        return pad <= 0 ? s : s + " ".repeat(pad);
    }

    static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    static String fmtCap(String v) {
        if (v.isEmpty()) return "";
        try {
            double n = Double.parseDouble(v);
            if (n > 1e12) return String.format("%.2fT", n / 1e12);
            if (n > 1e9) return String.format("%.1fB", n / 1e9);
            if (n > 1e8) return String.format("%.1f亿", n / 1e8);
            return v;
        } catch (Exception e) { return v; }
    }

    static String rawAttr(String json, String key) {
        if (json == null) return "";
        String q = "\"" + key + "\":{";
        int i = json.indexOf(q);
        if (i < 0) return "";
        i += q.length() - 1;
        int depth = 0;
        for (int j = i; j < json.length(); j++) {
            char c = json.charAt(j);
            if (c == '{') depth++;
            else if (c == '}') { depth--; if (depth == 0) return json.substring(i, j + 1); }
        }
        return "";
    }

    static String between(String s, String open, String close) {
        int i = s.indexOf(open);
        if (i < 0) return "";
        i += open.length();
        int end = close != null ? s.indexOf(close, i) : s.length();
        return end > i ? s.substring(i, end) : "";
    }

    static String fmtChg(String c, String o) {
        try {
            double p = (Double.parseDouble(c) - Double.parseDouble(o)) / Double.parseDouble(o) * 100;
            return String.format(" %+.2f%%", p);
        } catch (Exception e) { return ""; }
    }

    static String pad(String s, int n) {
        while (s.length() < n) s = " " + s;
        return s;
    }

    static void err(String json) {
        println(RED + "错误: " + attr(json, "error") + RESET);
        String help = attr(json, "help");
        if (!help.isBlank()) println(YELLOW + help + RESET);
    }

    static String fmt(double v) { return String.format("%.2f", v); }
    static void println(String s) { System.out.println(s); }
}
