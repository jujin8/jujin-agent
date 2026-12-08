package com.jujin.agent.assess.store;

import com.jujin.agent.storage.Market;
import com.jujin.agent.config.StorageLayout;
import com.jujin.agent.config.StoragePaths;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 缓存键必须包含**模型** —— 依据是 2026-11-11 的一次真实事故：
 * 用故障桩做的注入测试把当日分析师缓存写脏（缓存键只有 code+role+date+style），
 * 真实模型跑同一只票直接命中，把桩文本当成分析结果，全程不报错。
 *
 * <p>这条测试钉住：换模型 → 不命中；同模型 → 命中。
 */
class AnalystCacheTest {

    @TempDir
    static Path testRoot;

    @BeforeAll
    static void isolateStorage() {
        try {
            StoragePaths.install(new StorageLayout(
                testRoot.resolve("home"), testRoot.resolve("app"), testRoot.resolve("data"),
                StorageLayout.HomeSource.DEFAULT_HOME, StorageLayout.DataSource.APP_DATA));
        } catch (IllegalStateException alreadyInstalled) {
            // Another test in the same fork already installed a suite-wide layout.
        }
    }

    private static final String CODE = "CACHEPROBE" + System.nanoTime();
    private static final LocalDate DAY = LocalDate.of(2026, 11, 11);

    @Test
    void differentModelsDoNotShareCache() {
        AnalystCache.save("local", CODE, Market.CN, "analyst_technical", DAY,
            "真实模型给的结论", "bullish", 72, "value", "model-a");

        var same = AnalystCache.load("local", CODE, Market.CN, "analyst_technical", DAY, "value", "model-a");
        assertNotNull(same, "同模型必须命中");
        assertEquals("真实模型给的结论", same.summary());

        assertNull(AnalystCache.load("local", CODE, Market.CN, "analyst_technical", DAY, "value", "model-b"),
            "换模型不能命中旧缓存");
        assertNull(AnalystCache.load("local", CODE, Market.CN, "analyst_technical", DAY, "value", ""),
            "未声明模型（测试替身/桩）与具名模型互不命中");
    }

    /** 空模型统一落成 unknown 段，文件名可读、不出现空段。 */
    @Test
    void blankModelGetsStableSegment() {
        AnalystCache.save("local", CODE, Market.CN, "analyst_news", DAY, "桩内容", "neutral", 50, "value", "");
        assertNotNull(AnalystCache.load("local", CODE, Market.CN, "analyst_news", DAY, "value", ""));
        assertNull(AnalystCache.load("local", CODE, Market.CN, "analyst_news", DAY, "value", "deepseek-v4-flash"));
    }
    /** 账户记忆/心法会进分析师 prompt —— 不同账户绝不能复用同一份缓存。 */
    @Test
    void differentAccountsDoNotShareCache() {
        AnalystCache.save("alice", CODE, Market.CN, "analyst_technical", DAY,
            "alice 的结论", "bullish", 70, "value", "model-a");
        assertNotNull(AnalystCache.load("alice", CODE, Market.CN, "analyst_technical", DAY, "value", "model-a"));
        assertNull(AnalystCache.load("bob", CODE, Market.CN, "analyst_technical", DAY, "value", "model-a"));
    }

    /** 失败态/空洞缓存不能被当成“今天已有分析”：否则 error_analyst_* 不会写，PM 看不到缺失维度。 */
    @Test
    void failureEntriesAreNotReusedOrWritten() {
        assertFalse(new AnalystCache.Entry("政策分析暂不可用", "neutral", 50).usable());
        assertFalse(new AnalystCache.Entry("retry exhausted", "neutral", 50).usable());
        assertFalse(new AnalystCache.Entry("有效结论", "neutral", 0).usable());
        assertTrue(new AnalystCache.Entry("政策面平稳", "neutral", 55).usable());

        AnalystCache.save("local", CODE, Market.CN, "analyst_policy", DAY,
            "政策分析暂不可用", "neutral", 50, "value", "model-a");
        assertNull(AnalystCache.load("local", CODE, Market.CN, "analyst_policy", DAY,
            "value", "model-a"), "失败态不能被写入并复用");
    }

    /** 旧版本已经把失败文案写进磁盘：读取时也必须拒绝，而不是当天继续复用。 */
    @Test
    void legacyFailureCacheIsIgnoredOnLoad() throws Exception {
        AnalystCache.save("local", CODE, Market.CN, "analyst_policy", DAY,
            "有效政策结论", "neutral", 55, "value", "legacy-model");
        Path dir = StoragePaths.home().resolve(
            StoragePaths.accountDiagnosisAnalystCache("local"));
        Path file;
        try (var files = Files.list(dir)) {
            file = files.filter(p -> p.getFileName().toString().contains(CODE))
                .filter(p -> p.getFileName().toString().contains("analyst_policy"))
                .findFirst().orElseThrow();
        }
        Files.writeString(file, Files.readString(file)
            .replace("有效政策结论", "政策分析暂不可用"));

        assertNull(AnalystCache.load("local", CODE, Market.CN, "analyst_policy", DAY,
            "value", "legacy-model"), "旧失败缓存必须在读取时被丢弃");
    }


    @Test
    void punctuationIsPartOfTheKeyNotJustACleaningStep() {
        AnalystCache.save("local", CODE, Market.CN, "analyst_policy", DAY,
            "gpt-4o 的结论", "neutral", 60, "value", "gpt-4o@https://a.example/v1");
        assertNotNull(AnalystCache.load("local", CODE, Market.CN, "analyst_policy", DAY,
            "value", "gpt-4o@https://a.example/v1"));
        assertNull(AnalystCache.load("local", CODE, Market.CN, "analyst_policy", DAY,
            "value", "gpt4o@https://a.example/v1"),
            "清洗后会碰撞的 modelKey 必须由短哈希区分");
        assertNull(AnalystCache.load("local", CODE, Market.CN, "analyst_policy", DAY,
            "value", "gpt-4o@https://b.example/v1"));
    }
}
