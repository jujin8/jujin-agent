package com.jujin.agent.runtime.run;

import java.util.Map;
import java.util.Optional;

/**
 * 原子提交 "新建 run + 入 execution queue" 的端口。
 *
 * <p>{@link RunJobDispatch} 只负责把已经存在的 run 入队；本端口进一步收口了
 * cloud 的崩溃窗口：run 行与 queue 行必须由同一个存储事务创建。local 返回空
 * Optional，调用方回退到原内存/文件 run + 进程内执行。
 */
public interface RunJobSubmissionPort {

    record Submission(String kind, String accountId, String title, Map<String, String> payload) {
        public Submission {
            if (kind == null || kind.isBlank()) throw new IllegalArgumentException("kind 不得为空");
            payload = payload == null ? Map.of() : Map.copyOf(payload);
        }
    }

    /** 成功返回 QUEUED run 快照；空 = 当前 profile 没有 durable submission。 */
    Optional<RunHandle> submit(Submission submission);

    /** local/测试默认：没有事务性执行队列。 */
    RunJobSubmissionPort INLINE = submission -> Optional.empty();
}
