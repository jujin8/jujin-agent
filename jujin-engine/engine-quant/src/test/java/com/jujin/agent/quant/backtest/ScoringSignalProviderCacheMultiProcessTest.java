package com.jujin.agent.quant.backtest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D14 多进程压测：4 个独立 JVM 同时对同一个评分缓存文件做原子写 + 读。
 *
 * <p>这是**人工压力测试**，默认不跑（CI 每次构建 4 个 JVM 太重）：
 * <pre>
 * D14_STRESS=true mvn -o -pl jujin-engine/engine-quant -am \
 *   -Dtest=ScoringSignalProviderCacheMultiProcessTest \
 *   -Dsurefire.failIfNoSpecifiedTests=false test
 * </pre>
 *
 * <p>断言：每个并发读者要么看到完整 500 条、要么看到“无文件/空”；绝不能看到
 * 半截 JSONL。压测结束后最终文件必须完整，且目录不能残留 {@code .tmp}。
 */
@EnabledIfEnvironmentVariable(named = "D14_STRESS", matches = "true")
class ScoringSignalProviderCacheMultiProcessTest {

    private static final int WORKERS = 4;
    private static final int ITERATIONS = 100;
    private static final int STOCK_COUNT = 500;

    @Test
    void concurrentProcessesNeverSeePartialJsonl(@TempDir Path tmp) throws Exception {
        Path home = tmp.resolve("home");
        Path data = tmp.resolve("data");
        Files.createDirectories(home);
        Files.createDirectories(data);
        // dataFingerprint 只取 mtime；这里给三个稳定文件，避免依赖真实数据根。
        for (String db : List.of("quote.db", "factor.db", "reference.db")) {
            Files.writeString(data.resolve(db), "stress");
        }

        var javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var cp = System.getProperty("surefire.test.class.path",
            System.getProperty("java.class.path"));
        var processes = new ArrayList<Process>();
        for (int i = 0; i < WORKERS; i++) {
            var cmd = List.of(javaBin, "-cp", cp,
                D14CacheStressMain.class.getName(), home.toString(), Integer.toString(ITERATIONS));
            var pb = new ProcessBuilder(cmd)
                .directory(tmp.toFile())
                .redirectErrorStream(true);
            pb.environment().put("JJ_HOME", home.toString());
            pb.environment().put("JJ_DATA", data.toString());
            processes.add(pb.start());
        }

        for (int i = 0; i < processes.size(); i++) {
            var p = processes.get(i);
            String out = new String(p.getInputStream().readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(p.waitFor(120, TimeUnit.SECONDS), "子进程 " + i + " 超时");
            assertEquals(0, p.exitValue(), "子进程 " + i + " 失败：\n" + out);
            assertTrue(out.contains("OK pid="), "子进程 " + i + " 输出异常：\n" + out);
        }

        Path cacheDir = home.resolve("outputs/batch/cache");
        java.nio.file.Path cacheFile;
        try (var files = Files.list(cacheDir)) {
            var jsonl = files.filter(p -> p.toString().endsWith(".jsonl")).toList();
            assertEquals(1, jsonl.size(), "同一版本应只有一个最终缓存文件：" + jsonl);
            cacheFile = jsonl.get(0);
        }
        var lines = Files.readAllLines(cacheFile).stream().filter(l -> !l.isBlank()).toList();
        assertEquals(STOCK_COUNT, lines.size(), "最终缓存必须完整");
        var codes = new java.util.HashSet<String>();
        for (String line : lines) {
            codes.add(com.jujin.agent.quant.contract.StockScoreJson.parse(
                com.jujin.freeway.commons.json.JsonUtils.parseObject(line)).code());
        }
        assertEquals(STOCK_COUNT, codes.size(), "最终缓存不能有重复/缺失股票");
        try (var files = Files.list(cacheDir)) {
            assertTrue(files.noneMatch(p -> p.toString().endsWith(".tmp")), "临时文件必须清理");
        }
    }
}
