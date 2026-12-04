package com.jujin.agent.abilities.portfolio;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;

/**
 * 组合快照的持久化端口 —— 业务计算留在 {@link PortfolioService}，换存储只换本接口。
 *
 * <p>本地实现是账户目录 JSON；cloud 实现是共享 Postgres。快照整体读写，
 * 因为组合的现金/交易/持仓必须一起更新，拆表写入只会制造中间态。
 *
 * <p>{@code version} 是云端的乐观锁：读改写必须带期望版本，冲突时由服务层重载重试。
 */
public interface PortfolioRepository {

    record Snapshot(BigDecimal cash, List<PortfolioService.Trade> trades,
                    List<PortfolioService.Holding> holdings, long version) {
        public Snapshot(BigDecimal cash, List<PortfolioService.Trade> trades,
                        List<PortfolioService.Holding> holdings) {
            this(cash, trades, holdings, 0);
        }
    }

    /** 云端 CAS 冲突；local 文件实现不会抛。 */
    final class ConflictException extends RuntimeException {
        public ConflictException(String message) { super(message); }
    }

    Snapshot load(String accountId);

    void save(String accountId, Snapshot snapshot);

    /** @return 写入后的新版本（local 可返回 expected+1） */
    default long save(String accountId, Snapshot snapshot, long expectedVersion) {
        save(accountId, snapshot);
        return expectedVersion + 1;
    }

    /** 本地实现的文件路径（测试/迁移用）；云端实现没有文件路径。 */
    default Path file(String accountId) {
        return null;
    }
}
