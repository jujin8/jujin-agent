package com.jujin.agent.cloud.store.job;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.runtime.job.JobStoreSubmissionPort;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Optional;

/** cloud 的 JobStore + queue 原子提交。 */
public final class PostgresJobStoreSubmission implements JobStoreSubmissionPort {

    private final Database db;

    @Inject
    public PostgresJobStoreSubmission(CloudDatabase database) {
        this.db = database.db();
    }

    @Override public boolean durable() { return true; }

    @Override
    public Optional<JobStore.Job> submit(Submission submission) {
        var job = submission.job();
        long now = System.currentTimeMillis();
        db.transaction(() -> {
            db.execute("INSERT INTO cloud_job(job_id, kind, state, percent, message, data, "
                    + "updated_at, version) VALUES (?, ?, ?, ?, ?, ?, ?, 1)",
                job.id(), job.kind(), job.state(), job.percent(), job.message(),
                JsonUtils.toJson(job.data()), now);
            db.execute("INSERT INTO cloud_run_job(run_id, kind, account_id, payload, state, "
                    + "attempts, available_at, created_at, updated_at) "
                    + "VALUES (?, ?, ?, ?, 'PENDING', 0, ?, ?, ?)",
                job.id(), job.kind(), submission.accountId() == null ? "" : submission.accountId(),
                JsonUtils.toJson(submission.payload()), now, now, now);
        });
        return Optional.of(new JobStore.Job(job.id(), job.kind(), job.state(), job.percent(),
            job.message(), job.data(), now, 1));
    }
}
