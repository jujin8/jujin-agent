package com.jujin.agent.storage.model;

import java.time.LocalDate;

/**
 * 一条分红送转记录（含除权除息日）。
 *
 * <p>为什么从 {@code EastMoneyDividendClient} 里搬出来：存储层（{@code AdjFactorStore}）
 * 要用它，而存储层不能依赖网络客户端。放在 model 包后，两边都指向同一份定义。
 *
 * @param exDate           除权除息日
 * @param bonusPerShare    每股送股
 * @param transferPerShare 每股转增
 * @param dividendPerShare 每股派息
 */
public record DividendRecord(LocalDate exDate, double bonusPerShare,
                             double transferPerShare, double dividendPerShare) { }
