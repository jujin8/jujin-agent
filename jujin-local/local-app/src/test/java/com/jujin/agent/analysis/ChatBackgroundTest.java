package com.jujin.agent.analysis;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.local.storage.account.AccountStore;
import com.jujin.agent.assess.memory.MemoryExtractor;
import com.jujin.agent.account.profile.InvestorProfile;
import com.jujin.agent.local.adapters.profile.UserProfileStore;
import com.jujin.agent.harness.prompt.ChatPrompt;
import com.jujin.agent.storage.memory.AgentMemoryStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 对话背景的装配：**画像压成一行、记忆进提示、没有就说不设置**。
 *
 * <p>这几条断言防的是"静默降级"：读不到画像/记忆时不会报错，只会让模型
 * 重新变成一个不认识用户的通用问答 —— 而那看起来完全正常。
 */
class ChatBackgroundTest {

    private static final Clock FIXED = Clock.fixed(
        LocalDate.of(2026, 11, 11).atTime(10, 0).atZone(com.jujin.agent.storage.MarketTime.CN_ZONE).toInstant(),
        com.jujin.agent.storage.MarketTime.CN_ZONE);

    @Test
    void assemblesDateProfileAndMemories(@TempDir Path home) {
        var accounts = new AccountStore(home);
        var profiles = new UserProfileStore(home);
        var memories = new AgentMemoryStore(new com.jujin.agent.local.adapters.memory.FileAgentMemoryRepository(home));
        var bg = new ChatBackground(accounts, profiles, memories, FIXED, null, true, false);

        profiles.save(new InvestorProfile("local",
            InvestorProfile.RiskTolerance.CONSERVATIVE,
            InvestorProfile.InvestmentHorizon.MEDIUM_TERM,
            InvestorProfile.InvestmentStyle.VALUE,
            new BigDecimal("100"), new BigDecimal("20"), null, null));
        memories.remember("local", "preference", "不碰 ST 股", "tool");

        var ctx = bg.forTurn("local", "s1");
        assertEquals(LocalDate.of(2026, 11, 11), ctx.today());
        assertTrue(ctx.profileLine().contains("保守型"), ctx.profileLine());
        assertTrue(ctx.profileLine().contains("中期"), ctx.profileLine());
        assertTrue(ctx.profileLine().contains("20"), "单笔上限要带上");
        assertTrue(ctx.memories().contains("不碰 ST 股"));

        String prompt = ChatPrompt.build(ctx);
        assertTrue(prompt.contains("2026-11-11"));
        assertTrue(prompt.contains("保守型"));
        assertTrue(prompt.contains("不碰 ST 股"));
        assertFalse(prompt.contains("未设置"), "有画像时不该出现「未设置」");
    }

    /** 没有画像/记忆时必须给空串，让提示词说"未设置"——而不是伪造一个默认用户。 */
    @Test
    void emptyWhenNothingConfigured(@TempDir Path home) {
        var bg = new ChatBackground(new AccountStore(home), new UserProfileStore(home),
            new AgentMemoryStore(new com.jujin.agent.local.adapters.memory.FileAgentMemoryRepository(home)), FIXED, null, true, true);

        var ctx = bg.forTurn("local", "s1");
        assertEquals("", ctx.profileLine());
        assertEquals("", ctx.memories());
        assertTrue(ChatPrompt.build(ctx).contains("未设置"));
    }

    /** 部分画像要标明"不完整"，提醒模型不要替用户假设缺的字段。 */
    @Test
    void partialProfileIsMarkedIncomplete() {
        var p = new InvestorProfile("local", InvestorProfile.RiskTolerance.AGGRESSIVE,
            null, null, null, null, null, null);
        String line = ChatBackground.oneLine(p);
        assertTrue(line.contains("进取型"), line);
        assertTrue(line.contains("不完整"), line);
    }

    /** 抽取关掉 = 不写新记忆，但旧记忆照样注入（两个开关是正交的）。 */
    @Test
    void extractOffProducesEmptyHookButStillInjects(@TempDir Path home) {
        var memories = new AgentMemoryStore(new com.jujin.agent.local.adapters.memory.FileAgentMemoryRepository(home));
        memories.remember("local", "preference", "不碰 ST 股", "tool");
        var bg = new ChatBackground(new AccountStore(home), new UserProfileStore(home),
            memories, FIXED, null, true, false);

        assertSame(com.jujin.agent.harness.memory.TurnMemoryHook.NONE, bg.memoryHook());
        assertTrue(bg.forTurn("local", "s1").memories().contains("不碰 ST 股"));
    }

    /** 注入关掉 = 提示里没有记忆，但抽取照旧（工具与记忆都不会丢）。 */
    @Test
    void injectOffHidesMemoriesOnly(@TempDir Path home) {
        var memories = new AgentMemoryStore(new com.jujin.agent.local.adapters.memory.FileAgentMemoryRepository(home));
        memories.remember("local", "preference", "不碰 ST 股", "tool");
        var bg = new ChatBackground(new AccountStore(home), new UserProfileStore(home),
            memories, FIXED, null, false, true);

        assertEquals("", bg.forTurn("local", "s1").memories());
        assertEquals(1, memories.count("local"), "关注入不该删记忆");
    }

    @Test
    void nullExtractorMeansNoHook(@TempDir Path home) {
        var bg = new ChatBackground(new AccountStore(home), new UserProfileStore(home),
            new AgentMemoryStore(new com.jujin.agent.local.adapters.memory.FileAgentMemoryRepository(home)), FIXED, null, true, true);
        assertSame(com.jujin.agent.harness.memory.TurnMemoryHook.NONE, bg.memoryHook());
        assertNotNull(new ChatBackground(null, null, null, null, null, false, false));
    }

    /** 依赖缺失时退化为空背景，绝不抛（对话不能因为拿不到画像而失败）。 */
    @Test
    void degradesGracefullyWithNoStores() {
        var bg = new ChatBackground(null, null, null, FIXED, null, true, false);
        var ctx = bg.forTurn("local", "s1");
        assertEquals("", ctx.profileLine());
        assertEquals("", ctx.memories());
    }

    /** 抽取器存在时才接上；它自己失败不影响（这里只确认接线形状）。 */
    @Test
    void hookIsWiredOnlyWhenEnabled(@TempDir Path home) {
        var extractor = new MemoryExtractor(null, new AgentMemoryStore(new com.jujin.agent.local.adapters.memory.FileAgentMemoryRepository(home)));
        var bg = new ChatBackground(new AccountStore(home), new UserProfileStore(home),
            new AgentMemoryStore(new com.jujin.agent.local.adapters.memory.FileAgentMemoryRepository(home)), FIXED, extractor, true, true);
        assertNotSame(com.jujin.agent.harness.memory.TurnMemoryHook.NONE, bg.memoryHook());
    }
    @Test
    void indexModeUsesBoundedSummariesAndMemoryReadHint(@TempDir Path home) {
        var memories = new AgentMemoryStore(new com.jujin.agent.local.adapters.memory.FileAgentMemoryRepository(home));
        String longText = "用户只做中线且单票不超过 20%，不碰 ST 股，回撤超过 15% 就减仓；"
            + "另外还要优先高股息低波动的蓝筹，避免追高，所有建议必须给止损位。".repeat(3);
        memories.remember("local", "preference", longText, "tool");
        var bg = new ChatBackground(new AccountStore(home), new UserProfileStore(home),
            memories, FIXED, null, true, false, true);

        String rendered = bg.forTurn("local", "s1").memories();
        assertTrue(rendered.contains("memory_read(id)"), rendered);
        assertTrue(rendered.contains("…"), "索引行必须截断正文: " + rendered);
        assertFalse(rendered.contains(longText), "完整正文不能整段进索引: " + rendered);
    }

}
