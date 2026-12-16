package com.jujin.agent.account.port;

import com.jujin.agent.account.model.Alert;
import java.util.List;

/** 价格预警的账户私有存储端口；本地 JSON / cloud Postgres 同一语义。 */
public interface AlertStorePort {

    List<Alert> load(String accountId);

    void save(String accountId, List<Alert> alerts);

    /**
     * 原子读改写（单账户串行）：默认实现兼容测试 fake；本地文件/云端 Postgres 覆盖为
     * 进程内锁/行锁，避免并发 add/remove/check 丢更新。
     */
    default List<Alert> update(String accountId, java.util.function.UnaryOperator<List<Alert>> mutate) {
        List<Alert> next = mutate.apply(new java.util.ArrayList<>(load(accountId)));
        save(accountId, next);
        return next;
    }

    /** 有预警数据的账户（定时检查要遍历它们）。 */
    List<String> accounts();
}
