package com.jujin.agent.scheduler;

import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.storage.db.PublicDatabases;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * **触发前置条件** —— 到点先做一次**便宜的检查**，决定这一轮要不要唤醒模型。
 *
 * <h2>为什么这是调度内核而不是优化</h2>
 * 定时任务最常见的失败不是"没跑"，而是**跑了但没内容**：周末也跑、停牌也跑、
 * 数据没更新也跑。每次都是一次完整的 agent 回合（token + 几分钟）。
 * 更糟的是产出全是"没有新变化" —— 用户很快就不看了。
 *
 * <p>所以"该不该跑"必须由**系统**判断，而不是写在 prompt 里让模型自己判断
 * （那已经烧掉一次调用了）。
 *
 * <h2>刻意只做两种</h2>
 * <ul>
 *   <li>{@code ALWAYS}：无条件</li>
 *   <li>{@code DATA_CHANGED}：自上次成功运行以来**有新数据**才跑
 *       （比较行情库最新交易日 + 各库行数签名）</li>
 * </ul>
 * cindy 用的是可执行 Node 脚本（最灵活也最难查）。这里先用内置判定 ——
 * 一个能被质疑、能被测试的条件，比一个万能钩子更可靠。
 */
public final class PreCondition {

    private static final Logger LOG = LoggerFactory.getLogger(PreCondition.class);

    public static final String ALWAYS = "ALWAYS";
    public static final String DATA_CHANGED = "DATA_CHANGED";

    private final PublicDatabases dbs;

    @Inject
    public PreCondition(PublicDatabases dbs) {
        this.dbs = dbs;
    }

    /** 判定结果：跑 or 跳过（带原因）。 */
    public record Verdict(boolean run, String reason) {
        public static Verdict proceed() { return new Verdict(true, null); }
        public static Verdict skip(String why) { return new Verdict(false, why); }
    }

    /**
     * @param condition ALWAYS / DATA_CHANGED（未知值按 ALWAYS 处理并告警 ——
     *                  宁可多跑一次，也不要因为拼错条件让任务永久静默）
     * @param lastDataSignature 上次运行时的**数据指纹**（不是结果指纹 ——
     *                          LLM 每次措辞都不同，用结果判断"没变化"永远不成立）
     */
    public Verdict evaluate(String condition, String lastDataSignature) {
        if (condition == null || condition.isBlank() || ALWAYS.equals(condition)) {
            return Verdict.proceed();
        }
        if (!DATA_CHANGED.equals(condition)) {
            LOG.warn("[schedule] 未知 condition={}，按 ALWAYS 处理", condition);
            return Verdict.proceed();
        }
        String now = dataSignature();
        if (lastDataSignature != null && now.equals(lastDataSignature)) {
            return Verdict.skip("数据自上次运行以来没有变化（" + now + "）");
        }
        return Verdict.proceed();
    }

    /**
     * 数据指纹：行情最新交易日 + 各库行数。
     *
     * <p>刻意做成**一条便宜查询集合**：它会在每次到点时跑一遍，
     * 不能比它省下的那次 agent 调用还贵。
     */
    public String dataSignature() {
        var sb = new StringBuilder();
        sb.append("bars:").append(count(StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM bars"));
        sb.append("|maxd:").append(scalar(StoragePaths.DB_QUOTE,
            "SELECT COALESCE(MAX(d),0) FROM bars"));
        sb.append("|factor:").append(count(StoragePaths.DB_FACTOR,
            "SELECT COUNT(*) FROM precomputed_factors"));
        sb.append("|news:").append(count(StoragePaths.DB_EVENT,
            "SELECT COUNT(*) FROM news"));
        return sb.toString();
    }

    private long count(String db, String sql) {
        return scalar(db, sql);
    }

    private long scalar(String dbName, String sql) {
        try {
            return dbs.db(dbName).query(sql).one(com.jujin.freeway.db.Row.class)
                .map(r -> r.longValue(r.columns().iterator().next()))
                .orElse(0L);
        } catch (RuntimeException e) {
            return 0L;     // 库还没建好 → 按"没有数据"处理
        }
    }
}
