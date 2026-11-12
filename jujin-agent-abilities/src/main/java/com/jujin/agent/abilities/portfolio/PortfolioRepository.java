package com.jujin.agent.abilities.portfolio;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;

/**
 * 组合快照的持久化端口 —— 业务计算留在 {@link PortfolioService}，换存储只换本接口。
 *
 * <p>本地实现是账户目录 JSON；cloud 实现是共享 Postgres。快照整体读写，
 * 因为组合的现金/交易/持仓必须一起更新，拆表写入只会制造中间态。
 */
public interface PortfolioRepository {

    record Snapshot(BigDecimal cash, List<PortfolioService.Trade> trades,
                    List<PortfolioService.Holding> holdings) {
    }

    Snapshot load(String accountId);

    void save(String accountId, Snapshot snapshot);

    /** 本地实现的文件路径（测试/迁移用）；云端实现没有文件路径。 */
    default Path file(String accountId) {
        return null;
    }
}
