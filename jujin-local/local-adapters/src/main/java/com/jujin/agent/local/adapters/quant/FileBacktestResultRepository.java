package com.jujin.agent.local.adapters.quant;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.quant.backtest.BacktestResult;
import com.jujin.agent.quant.backtest.BacktestResultRepository;
import com.jujin.agent.config.AtomicFile;
import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 回测结果持久化 — 写 outputs/backtest/ 目录。
 *
 * <h3>产出文件</h3>
 * <ol>
 *   <li>{@code latest_{strategyId}_result.json} — 各策略最新结果（每次覆盖；
 *       旧版本 {@code latest_result.json} 仍兼容读取）</li>
 *   <li>{@code {strategyId}_{start}_{end}_{timestamp}.{runId}.json}
 *       — 版本快照，runId 由 {@code BacktestJobService} 生成，
 *       用于 {@code GET /api/backtest/results/{runId}} 精确查找</li>
 *   <li>{@code log.jsonl} — 运行日志（JSONL 追加，每行一条摘要，含 runId）</li>
 * </ol>
 *
 * <h3>并发安全</h3>
 * <p>多个 virtual thread 可能同时完成回测。版本快照因包含唯一 runId 天然隔离；
 * {@code latest_*_result.json} 和 {@code log.jsonl} 的写入在 {@code synchronized}
 * 块内执行，防止行交错和文件损坏。
 */
public final class FileBacktestResultRepository implements BacktestResultRepository {

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss");

    private final Path outputDir;

    @Inject
    public FileBacktestResultRepository(@Inject("homeDir") Path homeDir) {
        this.outputDir = homeDir.resolve(StoragePaths.OUTPUTS_BACKTEST);
    }

    /**
     * 持久化完整的回测结果。
     *
     * @param result 回测结果（含 metrics / records / config）
     * @param runId  由 {@code BacktestJobService} 返回的唯一标识，
     *               嵌入文件名供 {@code GET /api/backtest/results/{runId}} 精确查找
     */
    @Override
    public void persist(BacktestResult result, String runId) {
        persist(result, runId, java.util.Map.of());
    }

    /**
     * 持久化回测结果，并附上**可复现性诊断**（如"这一跑用了实时补算的因子"）。
     *
     * <p>诊断跟着 runId 一起留档：两次同参数回测收益不同时，先看这里，
     * 而不是先怀疑引擎 —— 补算与否本来就会改变输入。
     */
    @Override
    public void persist(BacktestResult result, String runId, java.util.Map<String, Object> diagnostics) {
        try {
            Files.createDirectories(outputDir);

            var body = result.toJson();
            if (diagnostics != null && !diagnostics.isEmpty()) {
                body.put("diagnostics", diagnostics);
            }
            var json = JsonUtils.toJson(body);
            var cfg = result.config();
            var now = MarketTime.now().format(TS_FMT);
            var metrics = result.metrics();

            // 并发保护：多个 virtual thread 同时写 log.jsonl / latest_*_result.json
            // 时不会交错。版本快照因包含唯一 runId 天然隔离。
            synchronized (FileBacktestResultRepository.class) {
                // 1. 最新结果（按策略分文件，避免并发覆盖）
                var latestName = String.format("latest_%s_result.json", result.strategyId());
                AtomicFile.writeString(outputDir.resolve(latestName), json);

                // 2. 带时间戳 + runId 的版本快照（runId 确保并发安全 + 精确查找）
                var verName = String.format("%s_%s_%s_%s.%s.json",
                    result.strategyId(), cfg.startDate(), cfg.endDate(), now, runId);
                AtomicFile.writeString(outputDir.resolve(verName), json);

                // 3. 运行日志（追加摘要）：统一走 JSON 序列化，避免字符串拼接/locale 小数逗号破坏 JSONL。
                var logEntry = JsonUtils.object()
                    .put("runId", runId)
                    .put("strategy", result.strategyId())
                    .put("start", cfg.startDate().toString())
                    .put("end", cfg.endDate().toString())
                    .put("totalReturn", metrics.totalReturn())
                    .put("annReturn", metrics.annualizedReturn())
                    .put("sharpe", metrics.sharpe())
                    .put("maxDrawdown", metrics.maxDrawdown())
                    .put("sortino", metrics.sortino())
                    .put("calmar", metrics.calmar())
                    .put("winRate", metrics.winRate())
                    .put("trades", metrics.totalTrades())
                    .put("periods", metrics.totalPeriods())
                    .put("timestamp", now)
                    .put("realtimeSupplementedStocks",
                        num(diagnostics, "realtimeSupplementedStocks"))
                    .put("realtimeSupplementedDays",
                        num(diagnostics, "realtimeSupplementedDays"));
                Files.writeString(outputDir.resolve("log.jsonl"), JsonUtils.toJson(logEntry) + "\n",
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            }

        } catch (IOException e) {
            throw new RuntimeException("Failed to persist backtest result", e);
        }
    }

    @Override
    public java.util.Optional<JsonObject> find(String runId) {
        if (runId == null || runId.isBlank() || !Files.isDirectory(outputDir)) {
            return java.util.Optional.empty();
        }
        String suffix = "." + runId + ".json";
        try (var files = Files.list(outputDir)) {
            var match = files
                .filter(f -> f.getFileName().toString().endsWith(suffix))
                .findFirst();
            if (match.isEmpty()) return java.util.Optional.empty();
            return java.util.Optional.ofNullable(
                JsonUtils.parseObject(Files.readString(match.get())));
        } catch (IOException e) {
            return java.util.Optional.empty();
        }
    }

    @Override
    public java.util.List<JsonObject> recent(int limit) {
        Path log = outputDir.resolve("log.jsonl");
        if (!Files.exists(log) || limit <= 0) return java.util.List.of();
        try (var reader = Files.newBufferedReader(log, java.nio.charset.StandardCharsets.UTF_8)) {
            // 顺序流式读取，只保留末尾 limit 条非空摘要；不再整文件读入或依赖“读全部行再切尾”。
            var tail = new java.util.ArrayDeque<String>();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                tail.addLast(line);
                if (tail.size() > limit) tail.removeFirst();
            }
            var out = new java.util.ArrayList<JsonObject>();
            for (String raw : tail) {
                var obj = JsonUtils.parseObject(raw);
                if (obj != null) out.add(obj);
            }
            java.util.Collections.reverse(out);
            return java.util.List.copyOf(out);
        } catch (IOException e) {
            return java.util.List.of();
        }
    }

    @Override
    public java.util.Optional<JsonObject> latest() {
        if (!Files.isDirectory(outputDir)) return java.util.Optional.empty();
        Path chosen;
        try (var files = Files.list(outputDir)) {
            // 旧版本只有 latest_result.json；升级后新结果写 latest_<strategy>_result.json。
            // 必须按修改时间取最新，不能只要旧文件还在就永远返回旧快照。
            chosen = files
                .filter(p -> {
                    String name = p.getFileName().toString();
                    return "latest_result.json".equals(name)
                        || (name.startsWith("latest_") && name.endsWith("_result.json"));
                })
                .max(java.util.Comparator.comparingLong(FileBacktestResultRepository::mtime)
                    .thenComparing(p -> p.getFileName().toString()))
                .orElse(null);
        } catch (IOException e) {
            return java.util.Optional.empty();
        }
        if (chosen == null) return java.util.Optional.empty();
        try {
            return java.util.Optional.ofNullable(JsonUtils.parseObject(Files.readString(chosen)));
        } catch (IOException e) {
            return java.util.Optional.empty();
        }
    }

    private static long mtime(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static long num(java.util.Map<String, Object> m, String k) {
        if (m == null) return 0L;
        Object v = m.get(k);
        return v instanceof Number n ? n.longValue() : 0L;
    }
}
