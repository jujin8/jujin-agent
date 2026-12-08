package com.jujin.agent.cloud.store.job;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.runtime.run.RunHandle;
import com.jujin.agent.runtime.run.RunId;
import com.jujin.agent.runtime.run.RunJobSubmissionPort;
import com.jujin.agent.runtime.run.RunStatus;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

/**
 * cloud 的原子 run + queue 提交。
 *
 * <p>此前 {@link PostgresRunStore#create} 与 {@link PostgresRunJobQueue#enqueue}
 * 是两条独立 SQL；进程恰好死在中间会留下没有 queue 行的 QUEUED run。这里把两行
 * 放进同一个 PostgreSQL transaction，提交成功时二者要么都在，要么都不在。
 */
public final class PostgresRunJobSubmission implements RunJobSubmissionPort {

    private final Database db;
    private final Clock clock;

    @Inject
    public PostgresRunJobSubmission(CloudDatabase database) {
        this(database, Clock.systemUTC());
    }

    PostgresRunJobSubmission(CloudDatabase database, Clock clock) {
        this.db = database.db();
        this.clock = clock;
    }

    @Override
    public Optional<RunHandle> submit(Submission submission) {
        var id = RunId.generate(clock);
        long now = System.currentTimeMillis();
        db.transaction(() -> {
            db.execute("INSERT INTO cloud_run(run_id, account_id, kind, title, status, "
                    + "created_at, steps_done) VALUES (?, ?, ?, ?, ?, ?, 0)",
                id.value(), submission.accountId() == null ? "" : submission.accountId(),
                submission.kind(), submission.title(), RunStatus.QUEUED.name(), now);
            db.execute("INSERT INTO cloud_run_job(run_id, kind, account_id, payload, state, "
                    + "attempts, available_at, created_at, updated_at) "
                    + "VALUES (?, ?, ?, ?, 'PENDING', 0, ?, ?, ?)",
                id.value(), submission.kind(),
                submission.accountId() == null ? "" : submission.accountId(),
                JsonUtils.toJson(submission.payload()), now, now, now);
        });
        return Optional.of(new RunHandle(id, submission.kind(), submission.accountId(),
            submission.title(), RunStatus.QUEUED, Instant.ofEpochMilli(now),
            null, null, null, 0, null, null));
    }
}
