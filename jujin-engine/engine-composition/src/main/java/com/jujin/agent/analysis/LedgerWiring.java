package com.jujin.agent.analysis;

import com.jujin.agent.ledger.AttributionStore;
import com.jujin.agent.storage.port.AttributionPort;
import com.jujin.agent.storage.port.DecisionHistoryPort;
import com.jujin.freeway.ioc.Binder;

/**
 * 决策账本与归因的装配。
 *
 * <p>2026-11-10 从 `StorageWiring` 挪出来：账本的口径（T+N 回填、胜率、归因维度）
 * 是**业务规则**，改它和改一张表的 DDL 是完全不同的两件事。`storage` 只负责
 * "打开 accounts/&lt;id&gt;/account.db"，不知道里面记的是什么意思。
 *
 * <p>同一个实现注册了三个面孔：写端口 `AttributionPort`、读端口 `DecisionHistoryPort`
 * （PM 履历）、以及类本身（查询统计）。**写端口保持只写契约** —— 读走另一个端口，
 * 这样"谁在写账本"这件事仍然只有一处。
 */
final class LedgerWiring {

    void bind(Binder b) {
        b.bind(AttributionStore.class).to(AttributionStore.class);
        b.bind(AttributionPort.class).to(c -> c.get(AttributionStore.class));
        b.bind(com.jujin.agent.ledger.port.AttributionStorePort.class)
            .to(c -> c.get(AttributionStore.class));
        b.bind(DecisionHistoryPort.class).to(AttributionStore.class);
    }
}
