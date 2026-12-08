package com.jujin.agent.account.port;

import com.jujin.agent.storage.Market;

import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * 自选存储端口 —— 账户 + 市场是显式参数，实现可以是本地 JSON，也可以是云端表。
 *
 * <p>端口故意只包含读 / 原子改 / 覆盖写三种操作：调用方不能绕过 {@link #update}
 * 自己 load 再 save（并发下会互相覆盖，历史上踩过）。
 */
public interface WatchlistPort {

    Set<String> load(String accountId, Market market);

    Set<String> update(String accountId, Market market, UnaryOperator<Set<String>> mutate);

    void save(String accountId, Market market, Set<String> stocks);
}
