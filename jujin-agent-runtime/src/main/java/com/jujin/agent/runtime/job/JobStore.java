package com.jujin.agent.runtime.job;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 长任务的可观察状态端口 —— 回测 / 批量评分 / 预计算 / 数据回填共用。
 *
 * <p>只存**状态、进度和少量业务快照**，不存任务实现；local 用文件，cloud 用 Postgres。
 * 取消是持久化状态：执行方在安全边界查询 {@link #isCancelled}，不依赖提交副本的内存。
 */
public interface JobStore {

    String RUNNING = "RUNNING";
    String DONE = "DONE";
    String FAILED = "FAILED";
    String CANCELLED = "CANCELLED";
    String INTERRUPTED = "INTERRUPTED";

    /** 一条任务快照；{@code version} 由实现递增，调用方不需要维护。 */
    record Job(String id, String kind, String state, int percent, String message,
               Map<String, Object> data, long updatedAt, long version) {
        public Job {
            data = data == null ? Map.of() : Map.copyOf(data);
        }

        public boolean terminal() {
            return !RUNNING.equals(state);
        }
    }

    /** 写入/更新；已 CANCELLED 的任务不会被后续 RUNNING/DONE 覆盖。 */
    Job save(Job job);

    Optional<Job> get(String id);

    Optional<Job> latest(String kind);

    List<Job> recent(String kind, int limit);

    /** 该类型最近一条仍在 RUNNING 的任务 —— 跨副本判断"还有谁在跑"的唯一入口。 */
    default Optional<Job> running(String kind) {
        return recent(kind, 50).stream()
            .filter(j -> RUNNING.equals(j.state()))
            .findFirst();
    }

    /**
     * 该类型最近一条**还能取消**的任务：最新的那条如果是 RUNNING，
     * 或启动清理误标的 INTERRUPTED（执行方可能还活着），就返回它。
     * 已终态的任务不参与 —— 取消一个 DONE/FAILED 只会制造假成功。
     */
    default Optional<Job> cancellable(String kind) {
        return latest(kind).filter(j -> RUNNING.equals(j.state()) || INTERRUPTED.equals(j.state()));
    }

    /**
     * 把仍在执行（RUNNING）或"疑似已死但可能还活着"（INTERRUPTED）的任务改成 CANCELLED；
     * 已到终态/不存在返回 false。后者是为了跨副本取消不被启动清理的误标挡住。
     */
    boolean cancel(String id, String reason);

    boolean isCancelled(String id);

    /** 启动时把残留 RUNNING 标成 INTERRUPTED。 */
    int interruptRunning(String kind, String reason);
}
