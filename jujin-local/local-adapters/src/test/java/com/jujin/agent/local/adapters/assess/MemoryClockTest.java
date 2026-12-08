package com.jujin.agent.local.adapters.assess;

import com.jujin.agent.assess.store.DiagnosisMemory;

import com.jujin.agent.config.StoragePaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 记忆的"今天"来自**注入时钟**，不是墙上时间。
 *
 * <p>为什么这条非测不可：过期判断决定"一条经验还要不要影响下一次判断"。
 * 用墙上时间算，测试就只能靠等待（或假装今天是某天），而回测/重放也无从复现
 * "当时库里有什么"。这里的断言用同一个磁盘目录、两个不同的时钟去读 ——
 * 只有"日期真的来自时钟"才可能给出不同答案。
 */
class MemoryClockTest {

    private static final String ENTRY = """
        {"v":1,"ticker":"600519","investStyle":"value","market":"CN",
         "date":"2026-01-05","decision":"BUY","confidence":80,"position":30,
         "reasoning":"老判断","pending":false,"rawReturn":"+1.0%","alphaReturn":"-2.0%",
         "holdingDays":"40d","reflection":"老反思","importance":3,"expiresAt":"2026-01-12"}
        """;

    /** 固定时钟（UTC，某一瞬间）。 */
    private static Clock at(String isoInstant) {
        return Clock.fixed(Instant.parse(isoInstant), ZoneOffset.UTC);
    }

    @Test
    void expiryIsDecidedByTheInjectedClock(@TempDir Path home) throws Exception {
        Path dir = home.resolve(StoragePaths.STORE_DIAGNOSIS_MEMORY);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("600519_value.json"), ENTRY);

        // 同一个目录，两个时钟：过期日是 2026-01-12。
        assertFalse(stillVisible(home, at("2026-01-08T00:00:00Z")),
            "2026-01-08 时这条记忆还没过期，必须仍能进 prompt");
        assertTrue(stillVisible(home, at("2026-02-08T00:00:00Z")),
            "2026-02-08 时已过期，不能继续影响判断");
    }

    /**
     * 反证：**墙上时钟**下这条记忆早已过期（expiresAt 是 2026-01-12，今天是 2026-11-11）。
     * 若实现偷偷用 {@code LocalDate.now()}，上面第一条断言必然失败 —— 这条把"为什么能失败"钉住。
     */
    @Test
    void wallClockWouldHaveExpiredIt(@TempDir Path home) throws Exception {
        Path dir = home.resolve(StoragePaths.STORE_DIAGNOSIS_MEMORY);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("600519_value.json"), ENTRY);

        var defaultClock = new DiagnosisMemory(new MemoryFileIO(home.resolve(com.jujin.agent.config.StoragePaths.STORE_DIAGNOSIS_MEMORY), Clock.systemDefaultZone()), 50, Clock.systemDefaultZone());   // 便捷构造 = 系统时钟
        assertTrue(defaultClock.getPastContextForPrompt("600519", "value").isEmpty(),
            "系统时钟下这条 2026-01-12 过期的记忆不该再出现（否则说明 expiresAt 没被读）");
    }

    /** 用给定时钟读一次上下文，返回"是否被过滤掉（空）"。 */
    private static boolean stillVisible(Path home, Clock clock) {
        var mem = new DiagnosisMemory(new MemoryFileIO(home.resolve(com.jujin.agent.config.StoragePaths.STORE_DIAGNOSIS_MEMORY), clock), 50, clock);
        return mem.getPastContextForPrompt("600519", "value").isEmpty();
    }

    /** 顺带钉住：同一条目在两个时钟下的 expiresAt 完全相同（数据不随时钟漂移）。 */
    @Test
    void storedEntryDoesNotDriftWithTheClock(@TempDir Path home) throws Exception {
        Path dir = home.resolve(StoragePaths.STORE_DIAGNOSIS_MEMORY);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("600519_value.json"), ENTRY);

        var a = new AtomicReference<String>();
        var b = new AtomicReference<String>();
        a.set(new DiagnosisMemory(new MemoryFileIO(home.resolve(com.jujin.agent.config.StoragePaths.STORE_DIAGNOSIS_MEMORY), at("2026-01-08T00:00:00Z")), 50, at("2026-01-08T00:00:00Z"))
            .getEntry("600519", "value").expiresAt());
        b.set(new DiagnosisMemory(new MemoryFileIO(home.resolve(com.jujin.agent.config.StoragePaths.STORE_DIAGNOSIS_MEMORY), at("2026-02-08T00:00:00Z")), 50, at("2026-02-08T00:00:00Z"))
            .getEntry("600519", "value").expiresAt());
        assertEquals(a.get(), b.get(), "过期日是写入时定下的，不随读取时刻变化");
    }
}
