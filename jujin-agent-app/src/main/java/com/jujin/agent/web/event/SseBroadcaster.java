package com.jujin.agent.web.event;

import com.jujin.freeway.http.sse.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * SSE 广播器 — 每客户端一个串行队列 + 虚拟线程消费者。
 *
 * <p>解决同步发送的阻塞问题：{@link SseEmitter#send} 是同步阻塞写
 * （直接写 OutputStream + flush），慢客户端会拖住发布线程（回测执行线程）。
 * 本类把发送移到每客户端独立的虚拟线程，发布线程只付出队列 offer 的代价。
 *
 * <p>保序：同一客户端的事件按入队顺序发送（单消费者）。断线自动清理。
 */
public final class SseBroadcaster implements AutoCloseable {

    /** 注销哨兵 — 消费者取到后退出（字符串按引用比较，正常 SSE 内容不可能同引用）。 */
    private static final String POISON = "poison";

    /** 有界队列 — 挂死/慢客户端不无限堆积内存（溢出即丢弃，SSE 容忍丢事件）。 */
    private static final int QUEUE_CAPACITY = 1000;

    private final Map<SseEmitter, LinkedBlockingQueue<String>> clients = new ConcurrentHashMap<>();

    /** 注册客户端，启动其专属消费者线程。 */
    public void register(SseEmitter emitter) {
        var queue = new LinkedBlockingQueue<String>(QUEUE_CAPACITY);
        clients.put(emitter, queue);
        Thread.ofVirtual().name("sse-broadcast").start(() -> {
            try {
                while (true) {
                    String sse = queue.take();
                    if (sse == POISON) break;
                    try {
                        emitter.send(sse);
                    } catch (IOException e) {
                        break;  // 客户端断开
                    }
                }
            } catch (InterruptedException ignored) {
            } finally {
                clients.remove(emitter);
                try { emitter.close(); } catch (IOException ignored) {}
            }
        });
    }

    /** 广播一条 SSE 消息（有界队列 offer，绝不阻塞发布线程；溢出丢弃）。 */
    public void broadcast(String sse) {
        for (var queue : clients.values()) {
            queue.offer(sse);
        }
    }

    /** 显式注销（连接关闭时）— 消费者取到哨兵后退出并清理。 */
    public void unregister(SseEmitter emitter) {
        var queue = clients.get(emitter);
        if (queue != null) queue.offer(POISON);
    }

    /** 客户端是否仍注册（供连接线程自检退出 — 修复断线后心跳线程泄漏）。 */
    public boolean isRegistered(SseEmitter emitter) {
        return clients.containsKey(emitter);
    }

    /** 当前连接数。 */
    public int size() { return clients.size(); }

    @Override
    public void close() {
        for (var queue : clients.values()) {
            queue.offer(POISON);  // 让消费者线程退出
        }
        for (var emitter : clients.keySet()) {
            try { emitter.close(); } catch (IOException ignored) {}
        }
        clients.clear();
    }
}
