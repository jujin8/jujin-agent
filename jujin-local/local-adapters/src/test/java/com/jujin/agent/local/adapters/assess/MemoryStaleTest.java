package com.jujin.agent.local.adapters.assess;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.assess.core.MemoryCaliber;

import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemoryKeys;
import com.jujin.agent.assess.store.DiagnosisMemories;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **口径失效（staleness）** —— 历史反思在"口径已变"之后不能当同类可比的经验。
 *
 * <p>与 cindy 的差别：它存 `stale` 布尔（CI 写入时刻即判断时刻），
 * jujin **存指纹、读取时判断** —— 所以改口径立刻生效，不需要迁移历史文件。
 *
 * <p>三条纪律：
 * <ol>
 *   <li>**可证明才判死**：旧条目没标口径 → 不判失效（与"坏日期不算过期"同一原则）</li>
 *   <li>**失效不进统计**：准确率是"现在这一版判断可不可信"，混进旧口径样本等于自欺</li>
 *   <li>**失效仍在注入里出现，但带标注**：它是当时那套口径下的结论，有价值但不可比</li>
 * </ol>
 */
class MemoryStaleTest {

    /** 指纹包含结算语义版本 + 风格画像（持仓周期/单票上限/止损容忍）。 */
    @Test
    void caliberCapturesStyleAndSettlement() {
        String value = MemoryCaliber.current("value");
        assertTrue(value.startsWith("v" + MemoryCaliber.SETTLEMENT_VERSION), value);
        assertTrue(value.contains("|value|"), value);
        assertTrue(value.contains("h="), "必须含持仓周期: " + value);
        assertTrue(value.contains("pos="), "必须含单票上限: " + value);
        assertTrue(value.contains("sl="), "必须含止损容忍: " + value);

        // 同一输入必得同一串（可比较的前提）
        assertEquals(value, MemoryCaliber.current("value"));
        // 未知风格回落到默认画像，不抛
        assertNotNull(MemoryCaliber.current(null));
        assertNotNull(MemoryCaliber.current("不存在"));
    }

    /** 同口径 → 不失效。 */
    @Test
    void sameCaliberIsNotStale() {
        assertEquals("", MemoryCaliber.staleReason(MemoryCaliber.current("value"), "value"));
    }

    /** 口径变了 → 给出**人读的原因**（不是布尔）。 */
    @Test
    void changedCaliberExplainsWhy() {
        String old = "v0|value|h=120d|pos=30|sl=15";
        String why = MemoryCaliber.staleReason(old, "value");
        assertFalse(why.isEmpty());
        assertTrue(why.contains("口径已变"), why);
        assertTrue(why.contains("不可直接对比"), why);
        assertTrue(why.contains("v0/value"), "要能看出是哪两版: " + why);
    }

    /** 旧条目没标口径 → **不判失效**（不能因为缺字段把历史全判死）。 */
    @Test
    void unknownCaliberIsNotStale() {
        assertEquals("", MemoryCaliber.staleReason("", "value"));
        assertEquals("", MemoryCaliber.staleReason(null, "value"));
    }

    /** 失效条目：不进统计，但仍会出现在注入里（带标注）。 */
    @Test
    void staleIsExcludedFromStatsButAnnotatedInPrompt(@TempDir Path homeDir) throws Exception {
        Path dir = homeDir.resolve(com.jujin.agent.config.StoragePaths.STORE_DIAGNOSIS_MEMORY);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("600519_value.json"), """
            {"v":1,"ticker":"600519","investStyle":"value","market":"CN",
             "date":"2026-11-05","decision":"BUY","confidence":80,"position":30,
             "reasoning":"老判断","pending":false,"rawReturn":"+2.0%%","alphaReturn":"+3.0%%",
             "holdingDays":"40d","reflection":"老反思","importance":7,
             "expiresAt":"%s","caliber":"v0|value|h=120d|pos=30|sl=15"}
            """.formatted(MarketTime.today().plusDays(30)));

        var mem = new DiagnosisMemory(new MemoryFileIO(homeDir.resolve(com.jujin.agent.config.StoragePaths.STORE_DIAGNOSIS_MEMORY), java.time.Clock.systemDefaultZone()), 50, java.time.Clock.systemDefaultZone());

        // 注入：仍出现，但带口径提示
        String ctx = mem.getPastContextForPrompt("600519", "value");
        assertFalse(ctx.isBlank(), "失效条目仍应出现在注入里（有价值但不可比）");
        assertTrue(ctx.contains("口径提示"), "必须标注失效，否则模型会当成同类可比: " + ctx);
        assertTrue(ctx.contains("不可直接对比"), ctx);

        // 统计：不计入（用 getPa 校准上下文间接验证 —— 失效样本应产生空校准）
        String cal = mem.getCalibrationContext("600519", "value");
        assertEquals("", cal, "失效样本不得进校准统计，实际：" + cal);
    }

    @Test
    void expiredAndStaleBothFailCountable() {
        var today = LocalDate.of(2026, 11, 6);
        var expired = entry("2026-10-01", "2026-11-05", "");
        assertFalse(DiagnosisMemory.countable(expired, today), "过期不计数");

        var stale = entry("2026-10-01", "2026-12-05", "v0|value|h=1d");
        assertFalse(DiagnosisMemory.countable(stale, today), "口径失效不计数");

        var ok = entry("2026-10-01", "2026-12-05", MemoryCaliber.current("value"));
        assertTrue(DiagnosisMemory.countable(ok, today), "未过期且同口径 → 计数");
    }

    private static DiagnosisMemory.PastEntry entry(String date, String expiresAt, String caliber) {
        return new DiagnosisMemory.PastEntry("600519", "value", "CN", date, "BUY",
            80, 30, "理由", false, "+2.0%", "+3.0%", "40d", "反思", null, 7, expiresAt, caliber);
    }
}
