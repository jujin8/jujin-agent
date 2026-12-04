package com.jujin.agent.runtime.job;

import java.util.Map;
import java.util.Optional;

/**
 * JobStore 类长任务的原子提交端口。
 *
 * <p>{@link RunJobDispatch} 只能把已有状态入队；本端口把「写 JobStore 初始状态」
 * 与「写 cloud_run_job」收口到一个存储事务。local 返回空，调用方继续 inline。
 */
public interface JobStoreSubmissionPort {

    record Submission(JobStore.Job job, String accountId, Map<String, String> payload) {
        public Submission {
            if (job == null) throw new IllegalArgumentException("job 不得为空");
            payload = payload == null ? Map.of() : Map.copyOf(payload);
        }
    }

    /** 成功返回已落库的 JobStore 快照；空 = 当前 profile 没有 durable submission。 */
    Optional<JobStore.Job> submit(Submission submission);

    boolean durable();

    JobStoreSubmissionPort INLINE = new JobStoreSubmissionPort() {
        @Override public Optional<JobStore.Job> submit(Submission submission) {
            return Optional.empty();
        }
        @Override public boolean durable() { return false; }
    };
}
