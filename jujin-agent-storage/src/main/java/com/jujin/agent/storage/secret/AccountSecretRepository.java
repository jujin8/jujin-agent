package com.jujin.agent.storage.secret;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;

/**
 * 账户密钥的持久化端口 —— 上层只认这四个操作，不碰具体表实现。
 *
 * <p>实现住在 {@code storage.db.AccountSecretsStore}（本地 SQLite / cloud Postgres
 * 都经 {@code AccountDatabasePort}）；app 只注入本接口，避免上层直连表级实现。
 */
public interface AccountSecretRepository {

    /** 单键读取；未配置返回 empty（不是空串）。 */
    Optional<String> find(String accountId, String secretKey);

    /** 批量读取：只返回存在的键。 */
    Map<String, String> find(String accountId, Collection<String> secretKeys);

    /** 写入/覆盖。 */
    void put(String accountId, String secretKey, String value);

    /** 删除（不存在也视为成功）。 */
    void clear(String accountId, String secretKey);
}
