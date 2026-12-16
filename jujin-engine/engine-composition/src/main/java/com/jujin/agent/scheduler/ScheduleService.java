package com.jujin.agent.scheduler;

import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.scheduler.port.ScheduleStorePort;
import com.jujin.agent.abilities.automation.AutomationAbility;
import com.jujin.agent.scheduler.ScheduleStore;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工具面与存储之间的适配层：把 `AutomationAbility.Schedules` 的实现放在 app 侧。
 *
 * <p>这样 abilities 只认接口，不知道账户/库/线程这些细节（分层方向：abilities 不依赖 app）。
 */
public final class ScheduleService implements AutomationAbility.Schedules {

    private static final Logger LOG = LoggerFactory.getLogger(ScheduleService.class);

    private final ScheduleStorePort store;
    private final SessionStorePort sessions;
    private final ScheduleRunner runner;
    private final AccountDirectoryPort accounts;
    /** 手动运行去重：账户 + 任务 id，避免同一任务并发跑两份。 */
    private final Set<String> running = ConcurrentHashMap.newKeySet();

    /** 测试/无会话存储场景：不归档会话。 */
    public ScheduleService(ScheduleStorePort store) {
        this(store, null, null, null);
    }

    public ScheduleService(ScheduleStorePort store, SessionStorePort sessions) {
        this(store, sessions, null, null);
    }

    @Inject
    public ScheduleService(ScheduleStorePort store, SessionStorePort sessions,
                           ScheduleRunner runner, AccountDirectoryPort accounts) {
        this.store = store;
        this.sessions = sessions;
        this.runner = runner;
        this.accounts = accounts;
    }

    @Override
    public String create(String accountId, String name, String prompt, String cron) {
        return create(accountId, name, prompt, cron, "ALWAYS");
    }

    /** 带触发条件的创建（DATA_CHANGED = 数据没变就不唤醒模型）。 */
    public String create(String accountId, String name, String prompt, String cron, String condition) {
        long now = System.currentTimeMillis();
        long next = ScheduleStore.nextFireAt(cron, now);
        if (next <= 0) {
            return "cron 无法解析或不会有下一次触发：" + cron
                + "\n格式是「分 时 * * 周几」，例如 `0 9 * * 1-5`。**没有创建任何任务**。";
        }
        String id = "sch-" + UUID.randomUUID().toString().substring(0, 8);
        try {
            store.create(accountId, id, name, prompt, cron, next, condition, true);
        } catch (RuntimeException e) {
            LOG.warn("[schedule] 创建失败: {}", e.getMessage());
            return "创建失败：" + e.getMessage();
        }
        return String.format("已创建：%s（id=%s）\n下次触发：%s\n触发时会：%s",
            name, id, Instant.ofEpochMilli(next), prompt);
    }

    @Override
    public List<String> list(String accountId) {
        var out = new ArrayList<String>();
        for (var s : store.list(accountId)) {
            out.add(String.format("%s%s（id=%s）cron=%s 下次=%s 上次=%s%s",
                s.name(), s.paused() ? "［已暂停］" : "", s.id(), s.cron(),
                s.nextFireAt() > 0 ? Instant.ofEpochMilli(s.nextFireAt()).toString() : "未排期",
                s.lastStatus() == null ? "从未运行" : s.lastStatus(),
                s.lastError() == null || s.lastError().isBlank() ? "" : "（" + s.lastError() + "）"));
        }
        return out;
    }

    @Override
    public boolean cancel(String accountId, String id) {
        boolean deleted = store.delete(accountId, id);
        if (deleted && sessions != null) {
            String sid = ScheduleRunner.sessionId(id);
            try {
                if (sessions.exists(accountId, sid)) {
                    // 任务删除不物理删会话：自动化产物/历史仍可审计，只是不再出现在普通列表。
                    sessions.setVisible(accountId, sid, false);
                }
            } catch (RuntimeException e) {
                LOG.warn("[schedule] 归档 automation session 失败 {}: {}", sid, e.getMessage());
            }
        }
        return deleted;
    }

    /** 用户显式暂停：保留任务与历史，只是不再按 cron 触发。 */
    @Override
    public boolean pause(String accountId, String id) {
        var s = store.get(accountId, id);
        if (s == null) return false;
        return store.setPaused(accountId, id, true, 0);
    }

    /** 自动停用/暂停后的显式恢复：重置连续失败计数并重新按 cron 排期。 */
    @Override
    public boolean resume(String accountId, String id) {
        var s = store.get(accountId, id);
        if (s == null) return false;
        long next = ScheduleStore.nextFireAt(s.cron(), System.currentTimeMillis());
        if (next <= 0) return false;
        return store.setPaused(accountId, id, false, next);
    }

    /**
     * 手动触发一次任务：异步执行，不改变 cron 下次触发时间。
     *
     * <p>与 HTTP `/api/schedules/{id}/run` 共用这一份实现，工具和 TUI 不再各自维护
     * “正在运行”的判重集合。
     */
    @Override
    public RunResult run(String accountId, String id) {
        if (store == null) return new RunResult(RunOutcome.UNSUPPORTED, "定时任务存储未装配。");
        var schedule = store.get(accountId, id);
        if (schedule == null) {
            return new RunResult(RunOutcome.NOT_FOUND, "没有这个定时任务：" + id);
        }
        if (runner == null || accounts == null) {
            return new RunResult(RunOutcome.UNSUPPORTED, "当前调度实现不支持手动运行。");
        }
        var account = accounts.find(accountId).orElse(null);
        if (account == null) {
            return new RunResult(RunOutcome.ACCOUNT_MISSING, "账户不存在：" + accountId);
        }
        String key = accountId + ":" + id;
        if (!running.add(key)) {
            return new RunResult(RunOutcome.BUSY, "任务已在手动运行：" + id);
        }
        // 与 cron 共用 schedule 租约：先原子占租约，避免手动与定时触发同时跑同一会话，
        // 也避免另一方把它当成失败计入连续失败/自动停用。手动租约不改 next_fire_at。
        String owner = "manual-" + UUID.randomUUID();
        if (!store.claimManual(accountId, id, owner, ScheduleLoop.LEASE_TTL_MS)) {
            running.remove(key);
            return new RunResult(RunOutcome.BUSY, "任务正在运行：" + id);
        }
        try {
            Thread.ofVirtual().name("schedule-manual-" + id).start(() -> {
                try {
                    var fresh = store.get(accountId, id);
                    runner.fireManual(account, fresh != null ? fresh : schedule, owner);
                } catch (RuntimeException e) {
                    // 尽量释放租约并记录 last_error；已正常收口时 owner 条件不匹配，是幂等空操作。
                    try {
                        store.finishManual(accountId, id, owner, false, String.valueOf(e.getMessage()));
                    } catch (RuntimeException releaseErr) {
                        LOG.warn("[schedule] 手动运行失败后释放租约失败 {}: {}",
                            id, releaseErr.getMessage());
                    }
                    LOG.warn("[schedule] 手动运行失败 {}: {}", id, e.getMessage());
                } finally {
                    running.remove(key);
                }
            });
        } catch (RuntimeException e) {
            try {
                store.finishManual(accountId, id, owner, false, String.valueOf(e.getMessage()));
            } catch (RuntimeException releaseErr) {
                LOG.warn("[schedule] 手动运行启动失败后释放租约失败 {}: {}", id, releaseErr.getMessage());
            }
            running.remove(key);
            return new RunResult(RunOutcome.UNSUPPORTED, "无法启动手动运行：" + id);
        }
        return new RunResult(RunOutcome.STARTED,
            "已提交手动运行：" + id + "（结果写入任务运行历史，不改变下次 cron）");
    }

}
