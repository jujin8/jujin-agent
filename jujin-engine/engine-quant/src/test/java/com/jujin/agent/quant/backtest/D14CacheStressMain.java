package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.strategy.MomentumPlugin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * D14 多进程压测子进程：同一目录、同一版本缓存文件反复原子写和读。
 *
 * <p>由 {@link ScoringSignalProviderCacheMultiProcessTest} 通过独立 JVM 启动。
 * 只有 {@code saveToDisk}/{@code loadFromDisk} 同包的测试代码能调用它们，
 * 所以这个入口放在 test sources，不污染生产 API。
 */
public final class D14CacheStressMain {

    private static final LocalDate DATE = LocalDate.of(2025, 6, 2);
    private static final int STOCK_COUNT = 500;

    private D14CacheStressMain() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: D14CacheStressMain <home> <iterations>");
            System.exit(2);
        }
        Path home = Path.of(args[0]);
        int iterations = Integer.parseInt(args[1]);
        Files.createDirectories(home);

        var provider = new ScoringSignalProvider(new MomentumPlugin(),
            null, null, null, null, null, null, null)
            .withAppDir(home)
            .withCacheMaxDays(30);
        var expected = scores();

        for (int i = 0; i < iterations; i++) {
            provider.saveToDisk(DATE, expected);
            var loaded = provider.loadFromDisk(DATE);
            if (loaded != null && loaded.size() != expected.size()) {
                System.err.println("partial read: expected=" + expected.size()
                    + " actual=" + loaded.size() + " iteration=" + i);
                System.exit(3);
            }
        }
        // 最后一个进程保证留下一个完整文件，即使前面的写被覆盖。
        provider.saveToDisk(DATE, expected);
        System.out.println("OK pid=" + ProcessHandle.current().pid()
            + " iterations=" + iterations);
    }

    private static List<StockScore> scores() {
        var list = new ArrayList<StockScore>(STOCK_COUNT);
        for (int i = 0; i < STOCK_COUNT; i++) {
            String code = String.format("%06d", i);
            list.add(new StockScore(code, "stock-" + i, "test", 50, 60, 55, 50, 70, 65, 60,
                50, 55, 50, 50, 50, 10, 0, 0, 0, 0));
        }
        return list;
    }
}
