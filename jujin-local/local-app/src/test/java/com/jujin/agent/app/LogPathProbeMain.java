package com.jujin.agent.app;

import com.jujin.agent.local.AgentApp;

import org.slf4j.LoggerFactory;

/**
 * 子进程探针：验证"日志落在哪"。
 *
 * <p>为什么必须开子进程：freeway 的 JUL 配置只在**第一次取 logger** 时读取一次
 * （`JULLoggerServiceProvider` → `JULEnhancer.configure()`），此后进程内再也改不回来。
 * 同一个 JVM 里跑不出"改之前/改之后"两种结果，只能 fork。
 *
 * <p>用法：{@code java -Duser.home=<tmp> -Dprobe.configure=true LogPathProbeMain}
 * <ul>
 *   <li>{@code -Dprobe.configure=true} —— 先调 {@link AgentApp#configureLogPaths()} 再取 logger</li>
 *   <li>省略 —— 直接取 logger（复现修复前的行为）</li>
 * </ul>
 */
public final class LogPathProbeMain {

    private LogPathProbeMain() { }

    public static void main(String[] args) {
        if (Boolean.getBoolean("probe.configure")) {
            AgentApp.configureLogPaths();
        }
        var log = LoggerFactory.getLogger("com.jujin.agent.scheduler");
        log.info("probe-line");
        // 给异步 flush 一点时间
        try {
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
