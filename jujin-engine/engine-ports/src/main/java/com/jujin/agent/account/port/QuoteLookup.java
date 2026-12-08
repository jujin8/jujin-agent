package com.jujin.agent.account.port;

import java.math.BigDecimal;

/**
 * 取一只标的的最新价 —— 告警**只需要这一件事**。
 *
 * <p>从 {@code market} 抽出这个口子的原因很具体：`AlertService` 原来直接吃
 * `TencentQuoteClient`，于是 account 依赖 market；而 market 的采集（`DataCollector`）
 * 与板块衍生（`SectorDerivedService`）又要读 `WatchlistStore` —— 两个模块**互相依赖**，
 * Maven 直接拒建（reactor 报 cyclic reference）。
 *
 * <p>方向定案：**account 在下，market 在上**（采集要读自选，这是真实的先后关系），
 * 告警对行情的需求用一个单方法的口子表达，实现由 `app` 注入。
 *
 * <p>为什么不复用 `TencentQuoteClient` 的类型：那会把"行情客户端长什么样"这个细节
 * 带回 account 里，环又回来了。这里只承诺一个 {@link BigDecimal}。
 */
@FunctionalInterface
public interface QuoteLookup {

    /** 最新价；取不到返回 {@code null}（告警侧按"本次跳过"处理，不抛）。 */
    BigDecimal latestPrice(String code);
}
