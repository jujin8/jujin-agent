package com.jujin.agent.local.adapters.assess;

import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemoryKeys;
import com.jujin.agent.assess.store.DiagnosisMemories;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Files;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 记忆的**分级与过期** —— 补的是"模型的一句猜测与验证过的定论同权同寿命"这个缺口。
 *
 * <p>三条纪律：
 * <ol>
 *   <li>**定级看回填结果，不看模型自评**（模型正是被检验的对象）</li>
 *   <li>**TTL 从结算日算**，不从判断日算（否则观察期被 TTL 吃掉）</li>
 *   <li>**过期即不进 prompt**，但数据不删 —— 账本保留全部决策，统计不受影响</li>
 * </ol>
 */
class MemoryImportanceTest {

    // ── 定级 ────────────────────────────────────────────────

    /** 超额越大定级越高，但 10 只留给用户确认。 */
    @Test
    void importanceScalesWithAlpha() {
        assertEquals(9, DiagnosisMemory.importanceFrom("BUY", 0.08, 0.06), "超额 6% → 9");
        assertEquals(7, DiagnosisMemory.importanceFrom("BUY", 0.05, 0.03), "超额 3% → 7");
        assertEquals(6, DiagnosisMemory.importanceFrom("BUY", 0.02, 0.01), "超额 1% → 6");
        assertTrue(DiagnosisMemory.importanceFrom("BUY", 0.30, 0.50) <= 9,
            "再高的超额也不给 10 —— 10 只能由用户确认");
    }

    /** 跑输 / 方向错 → 快速过期，但**不立刻删**（错的经验也有价值）。 */
    @Test
    void negativeAlphaGetsLowImportanceNotDeletion() {
        int bad = DiagnosisMemory.importanceFrom("BUY", -0.02, -0.10);
        assertTrue(bad >= 1 && bad <= 2, "显著跑输应落到 1–2，实际 " + bad);
        assertEquals(7, DiagnosisMemory.ttlDaysFor(bad), "低分记忆 7 天过期（不是立刻删）");
    }

    /** 方向对但没超额 → 中间档（这是最常见的"看对了但没能力"）。 */
    @Test
    void directionOnlyIsMiddleBand() {
        int imp = DiagnosisMemory.importanceFrom("BUY", 0.03, -0.01);
        assertEquals(5, imp, "涨了但跑输 → 5");
    }

    // ── TTL ────────────────────────────────────────────────

    @Test
    void ttlByImportance() {
        assertEquals(7, DiagnosisMemory.ttlDaysFor(1));
        assertEquals(7, DiagnosisMemory.ttlDaysFor(4));
        assertEquals(30, DiagnosisMemory.ttlDaysFor(5));
        assertEquals(30, DiagnosisMemory.ttlDaysFor(9));
        assertEquals(0, DiagnosisMemory.ttlDaysFor(10), "10 = 永久");
    }

    @Test
    void expiredAtBoundary() {
        var today = LocalDate.of(2026, 11, 6);
        var e = entry("2026-10-01", 5, "2026-11-05");   // 昨天到期
        assertTrue(e.expired(today), "到期日在前 → 已过期");

        var keep = entry("2026-10-01", 5, "2026-11-07");
        assertFalse(keep.expired(today), "明天到期 → 还没过期");

        var forever = entry("2020-01-01", 10, "");
        assertFalse(forever.expired(today), "expiresAt 空 = 永久");
    }

    /** 坏日期不当作过期 —— 宁可多留，不静默丢记忆。 */
    @Test
    void malformedExpiryIsNotExpired() {
        assertFalse(entry("2026-01-01", 5, "not-a-date").expired(LocalDate.of(2026, 11, 6)));
    }

    /** TTL 从**结算日**起算：判断日 + 30 天 ≠ 结算日 + 30 天。 */
    @Test
    void ttlCountsFromResolutionNotJudgement() {
        var base = LocalDate.of(2026, 11, 6);
        assertEquals("2026-12-06", DiagnosisMemory.expiresAtFor(7, base));
        assertEquals("2026-11-13", DiagnosisMemory.expiresAtFor(3, base));
        assertEquals("", DiagnosisMemory.expiresAtFor(10, base));
    }

    // ── 旧数据兼容 ──────────────────────────────────────────

    /** 旧文件没有 importance/expiresAt → 按待验证默认，且**不会永久占用**。 */
    @Test
    void legacyEntryLoadsWithDefaults(@TempDir Path homeDir) throws Exception {
        Path dir = homeDir.resolve(com.jujin.agent.config.StoragePaths.STORE_DIAGNOSIS_MEMORY);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("600519_value.json"), """
            {"v":1,"ticker":"600519","investStyle":"value","market":"CN",
             "date":"2026-01-05","decision":"BUY","confidence":80,"position":30,
             "reasoning":"老判断","pending":false,"rawReturn":"+1.0%","alphaReturn":"-2.0%",
             "holdingDays":"40d","reflection":"老反思"}
            """);

        var mem = new DiagnosisMemory(new MemoryFileIO(homeDir.resolve(com.jujin.agent.config.StoragePaths.STORE_DIAGNOSIS_MEMORY), java.time.Clock.systemDefaultZone()), 50, java.time.Clock.systemDefaultZone());
        var loaded = mem.getEntry("600519", "value");
        assertNotNull(loaded, "旧文件必须能读");
        assertEquals(DiagnosisMemory.DEFAULT_IMPORTANCE, loaded.importance(),
            "缺 importance → 按待验证默认");
        assertFalse(loaded.expiresAt().isBlank(),
            "缺 expiresAt 时要按日期推算，不能当永久");
    }

    // ── 注入 ────────────────────────────────────────────────

    /** 过期记忆不得进 prompt。 */
    @Test
    void expiredEntryIsNotInjected(@TempDir Path homeDir) throws Exception {
        var mem = new DiagnosisMemory(new MemoryFileIO(homeDir.resolve(com.jujin.agent.config.StoragePaths.STORE_DIAGNOSIS_MEMORY), java.time.Clock.systemDefaultZone()), 50, java.time.Clock.systemDefaultZone());
        // 直接写一条已过期的条目
        Path dir = homeDir.resolve(com.jujin.agent.config.StoragePaths.STORE_DIAGNOSIS_MEMORY);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("600519_value.json"), """
            {"v":1,"ticker":"600519","investStyle":"value","market":"CN",
             "date":"2020-01-05","decision":"BUY","confidence":80,"position":30,
             "reasoning":"老判断","pending":false,"rawReturn":"+1.0%","alphaReturn":"-2.0%",
             "holdingDays":"40d","reflection":"过期反思","importance":2,"expiresAt":"2020-01-12"}
            """);
        var fresh = new DiagnosisMemory(new MemoryFileIO(homeDir.resolve(com.jujin.agent.config.StoragePaths.STORE_DIAGNOSIS_MEMORY), java.time.Clock.systemDefaultZone()), 50, java.time.Clock.systemDefaultZone());
        String ctx = fresh.getPastContextForPrompt("600519", "value");
        assertEquals("", ctx, "过期条目不应注入，实际：" + ctx);
    }

    private static DiagnosisMemory.PastEntry entry(String date, int importance, String expiresAt) {
        return new DiagnosisMemory.PastEntry("600519", "value", "CN", date, "BUY",
            80, 30, "理由", false, "+1.0%", "-2.0%", "40d", "反思", null,
            importance, expiresAt, "");
    }
}
