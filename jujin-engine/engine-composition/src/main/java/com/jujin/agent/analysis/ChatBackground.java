package com.jujin.agent.analysis;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.account.profile.InvestorProfile;
import com.jujin.agent.account.profile.UserProfilePort;
import com.jujin.agent.harness.prompt.ChatContext;
import com.jujin.agent.harness.prompt.ChatContextSource;
import com.jujin.agent.harness.memory.TurnMemoryHook;
import com.jujin.agent.assess.memory.MemoryExtractor;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.storage.memory.AgentMemoryPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;

/**
 * 对话背景的**装配层实现**：把"日期 + 账户 + 画像 + 长期记忆"凑成一轮的
 * {@link ChatContext}，并把回合末的记忆抽取接到 harness 的端口上。
 *
 * <h2>为什么这个类在 app</h2>
 * 它是唯一同时知道"账户系统 / 画像 store / 记忆 store / 时钟 / 模型客户端"的地方 ——
 * 也就是**装配层**的定义。harness 只认 {@link ChatContextSource} 这个形状，
 * abilities 只提供工具与抽取器；谁把它们拼起来，只有 app 知道。
 *
 * <h2>三条硬约束</h2>
 * <ul>
 *   <li><b>不猜</b>：画像没设置就返回空串，由提示词明说"未设置，先问一句"，
 *       绝不在这里塞一个默认画像（默认保守型会让激进用户收到错的建议）；</li>
 *   <li><b>不拖慢</b>：记忆读取是内存缓存 + 单文件，成本可忽略；抽取走虚拟线程；</li>
 *   <li><b>不抛</b>：任何一步失败都退化成"少一点背景"，绝不让对话失败。</li>
 * </ul>
 */
public final class ChatBackground implements ChatContextSource {

    private static final Logger LOG = LoggerFactory.getLogger(ChatBackground.class);

    private final AccountDirectoryPort accounts;
    private final UserProfilePort profiles;
    private final AgentMemoryPort memories;
    private final Clock clock;
    private final MemoryExtractor extractor;
    /** 每轮注入最近记忆（关掉不影响 memory_* 工具，只是不再自动带上）。 */
    private final boolean inject;
    /** 回合末自动抽取（花一次快档模型调用；关掉不影响工具）。 */
    private final boolean extract;
    /** 注入索引而非全文：正文留给 memory_read，降低每轮 system prompt。 */
    private final boolean index;

    public ChatBackground(AccountDirectoryPort accounts, UserProfilePort profiles,
                          AgentMemoryPort memories, Clock clock,
                          MemoryExtractor extractor, boolean inject, boolean extract) {
        this(accounts, profiles, memories, clock, extractor, inject, extract, false);
    }

    public ChatBackground(AccountDirectoryPort accounts, UserProfilePort profiles,
                          AgentMemoryPort memories, Clock clock,
                          MemoryExtractor extractor, boolean inject, boolean extract,
                          boolean index) {
        this.accounts = accounts;
        this.profiles = profiles;
        this.memories = memories;
        this.clock = clock == null ? Clock.system(MarketTime.CN_ZONE) : clock;
        this.extractor = extractor;
        this.inject = inject;
        this.extract = extract;
        this.index = index;
    }

    @Override
    public ChatContext forTurn(String accountId, String sessionId) {
        LocalDate today = LocalDate.now(clock);
        String name = "";
        try {
            name = accounts == null ? "" : accounts.find(accountId)
                .map(com.jujin.agent.storage.AccountContext::accountName).orElse("");
        } catch (RuntimeException e) {
            LOG.debug("账户名读取失败: {}", e.getMessage());
        }

        String profileLine = "";
        try {
            profileLine = profiles == null ? ""
                : profiles.load(accountId).map(ChatBackground::oneLine).orElse("");
        } catch (RuntimeException e) {
            LOG.debug("画像读取失败: {}", e.getMessage());
        }

        String rendered = "";
        try {
            // 索引模式只给一行摘要 + id，正文按需 memory_read；全文模式保留旧行为。
            rendered = (!inject || memories == null) ? ""
                : index ? memories.injectIndexForPrompt(accountId)
                        : memories.injectForPrompt(accountId);
        } catch (RuntimeException e) {
            LOG.debug("长期记忆读取失败: {}", e.getMessage());
        }

        return new ChatContext(today, name, profileLine, rendered);
    }

    /** 回合末沉淀（harness 端口）。开关关掉 / 抽取器缺失时是 no-op。 */
    public TurnMemoryHook memoryHook() {
        if (!extract || extractor == null) return TurnMemoryHook.NONE;
        return this::afterTurn;
    }

    private void afterTurn(String accountId, String sessionId, List<AgentMessage> transcript) {
        int written = extractor.extract(accountId, sessionId, transcript);
        if (written > 0) {
            LOG.info("[memory] session={} 沉淀 {} 条长期记忆", sessionId, written);
        }
    }

    /**
     * 画像压成**一行**。
     *
     * <p>提示词里不能放 {@code ProfileFacts.describe()} 的多行块：它每行都带
     * "投资画像（账户：local）"这种标题，会白白吃掉预算，而且模型会把格式当内容抄进回答。
     */
    static String oneLine(InvestorProfile p) {
        if (p == null) return "";
        var parts = new java.util.ArrayList<String>();
        if (p.riskTolerance() != null) parts.add("风险承受 " + p.riskTolerance().label());
        if (p.horizon() != null) parts.add("期限 " + p.horizon().label());
        if (p.style() != null) parts.add("风格 " + p.style().label());
        if (p.totalCapital() != null) parts.add("总资金 " + trim(p.totalCapital()) + " 万元");
        if (p.maxSinglePosition() != null) {
            parts.add("单笔上限 " + trim(p.maxSinglePosition()) + " 万元");
        }
        if (parts.isEmpty()) return "";
        String line = String.join("；", parts);
        if (!p.isComplete()) line += "（画像不完整，缺的字段不要替用户假设）";
        return line;
    }

    private static String trim(java.math.BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }
}
