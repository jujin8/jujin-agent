package com.jujin.agent.scheduler;

import com.jujin.agent.abilities.automation.AutomationAbility;
import com.jujin.agent.data.AccountStore;
import com.jujin.agent.data.db.ScheduleStore;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 工具面与存储之间的适配层：把 `AutomationAbility.Schedules` 的实现放在 app 侧。
 *
 * <p>这样 abilities 只认接口，不知道账户/库/线程这些细节（分层方向：abilities 不依赖 app）。
 */
public final class ScheduleService implements AutomationAbility.Schedules {

    private static final Logger LOG = LoggerFactory.getLogger(ScheduleService.class);

    private final ScheduleStore store;
    private final AccountStore accounts;

    @Inject
    public ScheduleService(ScheduleStore store, AccountStore accounts) {
        this.store = store;
        this.accounts = accounts;
    }

    @Override
    public String create(String name, String prompt, String cron) {
        return create(name, prompt, cron, "ALWAYS");
    }

    /** 带触发条件的创建（DATA_CHANGED = 数据没变就不唤醒模型）。 */
    public String create(String name, String prompt, String cron, String condition) {
        long now = System.currentTimeMillis();
        long next = ScheduleStore.nextFireAt(cron, now);
        if (next <= 0) {
            return "cron 无法解析或不会有下一次触发：" + cron
                + "\n格式是「分 时 * * 周几」，例如 `0 9 * * 1-5`。**没有创建任何任务**。";
        }
        String accountId = accounts.current().accountId();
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
    public List<String> list() {
        String accountId = accounts.current().accountId();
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
    public boolean cancel(String id) {
        return store.delete(accounts.current().accountId(), id);
    }

}
