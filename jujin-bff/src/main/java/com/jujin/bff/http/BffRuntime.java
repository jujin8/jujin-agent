package com.jujin.bff.http;

import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;

/** BFF 进程级运行时：HTTP server + 对账调度器 + 可选存储资源，统一 close。 */
public final class BffRuntime implements AutoCloseable {

    private final HttpServer server;
    private final ExecutorService httpExecutor;
    private final ScheduledExecutorService reconciler;
    private final AutoCloseable storage;

    public BffRuntime(HttpServer server, ExecutorService httpExecutor,
               ScheduledExecutorService reconciler, AutoCloseable storage) {
        this.server = server;
        this.httpExecutor = httpExecutor;
        this.reconciler = reconciler;
        this.storage = storage;
    }

    public InetSocketAddress getAddress() { return server.getAddress(); }

    /** 测试/诊断：调度器是否已停止。 */
    public boolean reconcilerStopped() { return reconciler == null || reconciler.isShutdown(); }

    /** 兼容只停 HTTP 的调用；完整退出请用 close()。 */
    public void stop(int delaySeconds) {
        server.stop(delaySeconds);
        httpExecutor.shutdownNow();
    }

    @Override
    public void close() {
        stop(0);
        if (reconciler != null) reconciler.shutdownNow();
        if (storage != null) {
            try {
                storage.close();
            } catch (Exception ignored) {
                // 退出阶段不再让存储关闭异常掩盖主流程
            }
        }
    }
}
