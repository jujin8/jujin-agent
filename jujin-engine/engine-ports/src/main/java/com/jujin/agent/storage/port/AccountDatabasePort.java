package com.jujin.agent.storage.port;

import com.jujin.freeway.db.Database;

import java.util.Set;

/**
 * 账户私有库解析端口 —— 本地按账户开 SQLite，cloud 返回共享 Postgres schema。
 *
 * <p>本接口只回答"这个 accountId 用哪个 Database"，不理解表结构；业务 SQL 仍在
 * AttributionStore/ScheduleStore 等各自模块。
 */
public interface AccountDatabasePort {

    Database forAccount(String accountId);

    Set<String> openedAccounts();

    void close();
}
