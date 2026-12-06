package com.jujin.agent.quant.portfolio;

import java.math.BigDecimal;
import java.util.List;

/**
 * 组合持久化快照：现金/交易/持仓必须一起更新，仓储整体读写。
 *
 * <p>{@code version} 是云端的乐观锁版本；本地文件实现始终为 0。
 */
public record PortfolioSnapshot(BigDecimal cash, List<Trade> trades, List<Holding> holdings,
                                long version) {

    public PortfolioSnapshot(BigDecimal cash, List<Trade> trades, List<Holding> holdings) {
        this(cash, trades, holdings, 0);
    }
}
