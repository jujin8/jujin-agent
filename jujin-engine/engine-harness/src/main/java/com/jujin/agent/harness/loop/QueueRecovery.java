package com.jujin.agent.harness.loop;

import com.jujin.agent.session.SessionStore;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 启动时把**上次没跑完的排队输入**捡回来。
 *
 * <h2>为什么要有</h2>
 * 队列原来只在内存里。重启（升级、崩溃、机器休眠后进程被回收）之后，用户排在那儿的
 * 几条消息无声消失 —— 而用户看到的现象是"我明明发了"。丢掉的不是缓存，
 * 是**别人说出口的话**，这个不能靠"重启很少发生"糊过去。
 *
 * <h2>捡回来之后不自动跑</h2>
 * 恢复一律置为暂停（{@link TurnQueue#restore}）：跑起来要花模型钱，还可能产生外部
 * 副作用（存报告、建定时任务）；而重启中间隔了多久没人知道，队列里的内容可能已经过时。
 * 所以恢复只保证"还在、且看得见"，跑不跑由用户显式继续。
 *
 * <h2>为什么要扫目录而不是读配置</h2>
 * 按 {@code accounts/<id>/sessions/<sid>/queue.json} 扫：用户的输入不该因为
 * 某个账户在当前配置里没出现就被丢掉。
 */
public final class QueueRecovery {

    private static final Logger LOG = LoggerFactory.getLogger(QueueRecovery.class);

    private final SessionStorePort store;
    private final TurnQueue queue;

    @Inject
    public QueueRecovery(SessionStorePort store, TurnQueue queue) {
        this.store = store;
        this.queue = queue;
    }

    /**
     * 执行恢复。
     *
     * @return 恢复了多少个会话的队列（0 = 没有待恢复的，正常情况）
     */
    public int recover() {
        java.util.List<SessionStore.PendingQueue> pending;
        try {
            pending = store.pendingQueues();
        } catch (RuntimeException e) {
            // 恢复失败不能让整个应用起不来：队列可丢，服务不可停
            LOG.warn("排队输入恢复失败（按无排队处理）: {}", e.getMessage());
            return 0;
        }
        int sessions = 0;
        int messages = 0;
        for (var p : pending) {
            var items = p.queue().items().stream()
                .map(q -> new TurnQueue.Item(p.accountId(), p.sessionId(), q.message(), q.hitl(),
                    q.at(), q.messageWritten()))
                .toList();
            queue.restore(p.accountId(), p.sessionId(), items, p.queue().paused());
            sessions++;
            messages += items.size();
        }
        if (sessions > 0) {
            LOG.info("恢复了 {} 个会话的排队输入，共 {} 条（已置为暂停，等用户显式继续）",
                sessions, messages);
        }
        return sessions;
    }
}
