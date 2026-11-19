package com.jujin.agent.storage.setting;

import java.util.Map;
import java.util.Optional;

/**
 * 账户级非密钥配置的持久化端口。
 *
 * <p>实现住在 {@code storage.db.AccountSettingsStore}；app/content 只依赖本接口，
 * 避免上层直连表级实现（`check-packages` 守卫）。
 */
public interface AccountSettingRepository {

    /** 单键读取；未配置返回 empty（不是空串）。 */
    Optional<String> find(String accountId, String settingKey);

    /** 一次读出该账户的全部设置；没有则返回空 Map。 */
    Map<String, String> findAll(String accountId);

    /** 写入/覆盖。 */
    void put(String accountId, String settingKey, String value);

    /** 删除（不存在也视为成功）。 */
    void clear(String accountId, String settingKey);
}
