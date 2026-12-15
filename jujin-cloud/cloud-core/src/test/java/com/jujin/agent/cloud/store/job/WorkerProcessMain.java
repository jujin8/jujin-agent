package com.jujin.agent.cloud.store.job;

import com.jujin.agent.cloud.config.CloudPostgresConfig;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.runtime.run.RunId;
import com.jujin.agent.runtime.run.RunLease;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.time.Duration;

/**
 * 跨进程 Worker 崩溃接管的子进程入口（仅测试用）。
 *
 * <p>参数：{@code action kind runId leaseSeconds jdbcUrl user password}。
 * <ul>
 *   <li>{@code claim-a}：worker-a 领取后不 heartbeat，直接 {@code halt(0)} 模拟崩溃；</li>
 *   <li>{@code claim-b}：worker-b 领取（父进程已等过租约），heartbeat 后 complete。</li>
 * </ul>
 * 子进程自己设置 {@link CloudPostgresConfig} 系统属性，直接连父测试同一个 schema。
 */
public final class WorkerProcessMain {

    private WorkerProcessMain() {}

    public static void main(String[] args) {
        if (args.length < 7) {
            System.err.println("usage: WorkerProcessMain <action> <kind> <runId> <leaseSeconds> "
                + "<jdbcUrl> <user> <password>");
            System.exit(2);
        }
        String action = args[0];
        String kind = args[1];
        String runId = args[2];
        Duration lease = Duration.ofSeconds(Long.parseLong(args[3]));
        String workerId = action.equals("claim-a") ? "worker-a" : "worker-b";

        System.setProperty(CloudPostgresConfig.URL, args[4]);
        System.setProperty(CloudPostgresConfig.USERNAME, args[5]);
        System.setProperty(CloudPostgresConfig.PASSWORD, args[6]);

        CloudDatabase db = new CloudDatabase(
            SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties()));
        var queue = new PostgresRunJobQueue(db);

        var claimed = queue.claim(workerId, kind, lease);
        if (claimed.isEmpty()) {
            System.out.println("NO_CLAIM worker=" + workerId);
            System.out.flush();
            db.close();
            System.exit(3);
        }
        var claim = claimed.get();
        if (!claim.job().runId().value().equals(runId)) {
            System.out.println("WRONG_RUN expected=" + runId
                + " actual=" + claim.job().runId().value());
            System.out.flush();
            db.close();
            System.exit(4);
        }
        System.out.println("CLAIMED worker=" + workerId + " attempts=" + claim.attempts()
            + " runId=" + claim.job().runId().value());
        System.out.flush();

        if (action.equals("claim-a")) {
            // 模拟进程崩溃：不 heartbeat、不 complete、不关闭连接池。
            Runtime.getRuntime().halt(0);
        }

        RunId id = RunId.of(runId);
        var taskLease = new RunLease(workerId, claim.attempts());
        if (!queue.heartbeat(id, taskLease, lease)) {
            System.out.println("HEARTBEAT_FAILED worker=" + workerId);
            System.out.flush();
            db.close();
            System.exit(5);
        }
        if (!queue.complete(id, taskLease)) {
            System.out.println("COMPLETE_FAILED worker=" + workerId);
            System.out.flush();
            db.close();
            System.exit(6);
        }
        System.out.println("COMPLETED worker=" + workerId + " runId=" + runId);
        System.out.flush();
        db.close();
    }
}
