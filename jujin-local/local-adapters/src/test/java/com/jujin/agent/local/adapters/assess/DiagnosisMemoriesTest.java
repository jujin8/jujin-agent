package com.jujin.agent.local.adapters.assess;

import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.agent.assess.store.DiagnosisMemory;

import com.jujin.agent.config.StoragePaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 诊断记忆的**账户隔离** —— 这条测试就是 S5 里登记的那条"串味"的验收。
 *
 * <p>改之前：记忆全局一份，A 账户的诊断会出现在 B 账户的 prompt 里（"上次分析"是别人的）。
 * 现在账户维度由目录承载；这里用两个账户写同一条目、再各自读回来验证互不可见。
 */
class DiagnosisMemoriesTest {

    private static final String ENTRY = """
        {"v":1,"ticker":"600519","investStyle":"value","market":"CN",
         "date":"2026-01-05","decision":"BUY","confidence":80,"position":30,
         "reasoning":"{tag} 的判断","pending":false,"rawReturn":"+1.0%","alphaReturn":"-2.0%",
         "holdingDays":"40d","reflection":"{tag} 的反思","importance":9,"expiresAt":""}
        """;

    private static final Clock FIXED = Clock.fixed(Instant.parse("2026-01-08T00:00:00Z"), ZoneOffset.UTC);

    /** 两个账户写同名标的 → 各自只看到自己的那条。 */
    @Test
    void accountsDoNotSeeEachOther(@TempDir Path home) throws Exception {
        write(home, "alice", "alice");
        write(home, "bob", "bob");

        var memories = new DiagnosisMemories(new FileDiagnosisMemoryStore(home, FIXED), 50, FIXED);

        String aliceCtx = memories.forAccount("alice").getPastContextForPrompt("600519", "value");
        String bobCtx = memories.forAccount("bob").getPastContextForPrompt("600519", "value");

        assertFalse(aliceCtx.isBlank(), "alice 应该看到自己的记忆");
        assertFalse(bobCtx.isBlank(), "bob 应该看到自己的记忆");
        assertTrue(aliceCtx.contains("alice"), "alice 读到的必须是自己的：\n" + aliceCtx);
        assertFalse(aliceCtx.contains("bob"), "alice 不该看到 bob 的记忆：\n" + aliceCtx);
        assertTrue(bobCtx.contains("bob"));
        assertFalse(bobCtx.contains("alice"));
    }

    /** 没有账户就是错误 —— 静默回落会让"串味"以另一种形式回来。 */
    @Test
    void missingAccountFailsLoudly(@TempDir Path home) {
        var memories = new DiagnosisMemories(new FileDiagnosisMemoryStore(home, FIXED), 50, FIXED);
        var e = assertThrows(IllegalArgumentException.class, () -> memories.forAccount(" "));
        assertTrue(e.getMessage().contains("账户"), e.getMessage());
    }

    /** 旧位置（全局 store/diagnosis/memory）在启动时搬进 local 账户。 */
    @Test
    void legacyGlobalMemoryMovesIntoLocalAccount(@TempDir Path home) throws Exception {
        Path legacy = home.resolve(StoragePaths.STORE_DIAGNOSIS_MEMORY);
        Files.createDirectories(legacy);
        Files.writeString(legacy.resolve("600519_value.json"), ENTRY.replace("{tag}", "legacy"));

        var memories = new DiagnosisMemories(new FileDiagnosisMemoryStore(home, FIXED), 50, FIXED);

        String localCtx = memories.forAccount("local").getPastContextForPrompt("600519", "value");
        assertTrue(localCtx.contains("legacy"), "旧数据应归入 local 账户：\n" + localCtx);
        assertFalse(Files.exists(legacy.resolve("600519_value.json")), "迁移后旧文件不应留在原处");
        assertTrue(memories.accounts().contains("local"));
    }

    /** 目标账户已有数据时不迁移 —— 宁可不迁，也不覆盖。 */
    @Test
    void existingAccountDataIsNeverOverwritten(@TempDir Path home) throws Exception {
        Path legacy = home.resolve(StoragePaths.STORE_DIAGNOSIS_MEMORY);
        Files.createDirectories(legacy);
        Files.writeString(legacy.resolve("600519_value.json"), ENTRY.replace("{tag}", "legacy"));
        write(home, "local", "current");

        var memories = new DiagnosisMemories(new FileDiagnosisMemoryStore(home, FIXED), 50, FIXED);
        String ctx = memories.forAccount("local").getPastContextForPrompt("600519", "value");
        assertTrue(ctx.contains("current"), "已存在的账户数据优先，不能被旧数据覆盖：\n" + ctx);
    }

    private static void write(Path home, String accountId, String tag) throws Exception {
        Path dir = home.resolve(StoragePaths.accountDiagnosisMemory(accountId));
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("600519_value.json"), ENTRY.replace("{tag}", tag));
    }
}
