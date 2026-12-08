package com.jujin.agent.account.port;

import com.jujin.agent.storage.AccountContext;

import java.util.List;
import java.util.Optional;

/**
 * 账户目录端口 —— 只回答“这个 accountId 对应哪个数据分区”，不负责切换当前账户。
 *
 * <p>本地实现是 {@link AccountStore}（账户文件 + 当前偏好）；cloud 实现由 BFF 的
 * 内部 token / 账户快照提供，不能回落到本地账户文件。
 */
public interface AccountDirectoryPort {

    Optional<AccountContext> find(String accountId);

    List<AccountContext> list();
}
