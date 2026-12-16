package com.jujin.agent.http.support;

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

    /**
     * 注销哨兵 — 私有 Object 引用比较，外部广播的字符串内容不可能与其同引用
     * （旧实现用字面量 "poison" + ==，外部广播同内容字符串存在误杀消费者的理论风险）。
     */
    private static final Object POISON = new Object();

    /** 有界队列 — 挂死/慢客户端不无限堆积内存（溢出即丢弃，SSE 容忍丢事件）。 */
    private static final int QUEUE_CAPACITY = 1000;

    /** 订阅者：队列 + 账户作用域（{@code null} = 只收全局事件）+ 消费者线程。 */
    private static final class Client {
        final LinkedBlockingQueue<Object> queue;
        final String accountId;
        volatile Thread thread;

        Client(LinkedBlockingQueue<Object> queue, String accountId) {
            this.queue = queue;
            this.accountId = accountId;
        }
    }

    private final Map<SseEmitter, Client> clients = new ConcurrentHashMap<>();

    /**
     * 注册客户端，启动其专属消费者线程。
     *
     * @param accountId 该连接所属账户；{@code null} 只接收全局事件（{@code broadcast(null, …)}）。
     *                  账户作用域在注册时固定，广播时按账户过滤，不能靠客户端参数切换。
     */
    public void register(SseEmitter emitter, String accountId) {
        var queue = new LinkedBlockingQueue<Object>(QUEUE_CAPACITY);
        String scope = accountId == null || accountId.isBlank() ? null : accountId;
        var client = new Client(queue, scope);
        clients.put(emitter, client);
        var thread = Thread.ofVirtual().name("sse-broadcast").unstarted(() -> {
            try {
                while (true) {
                    Object item = queue.take();
                    if (item == POISON) break;
                    try {
                        emitter.send((String) item);
                    } catch (IOException | RuntimeException e) {
                        break;  // 客户端断开
                    }
                }
            } catch (InterruptedException e) {
                // 中断即退出：本 catch 在 while 之外，之后直接进 finally 清理，不会回循环
                Thread.currentThread().interrupt();
            } finally {
                clients.remove(emitter, client);
                try { emitter.close(); } catch (IOException ignored) {}
            }
        });
        client.thread = thread;
        thread.start();
    }

    private void detach(SseEmitter emitter, Client client) {
        clients.remove(emitter, client);
        client.queue.clear();
        client.queue.offer(POISON);
        var thread = client.thread;
        if (thread != null) thread.interrupt();
        // 慢/挂死客户端的阻塞写不响应中断时，关闭 emitter 让写返回 IOException 退出线程。
        try { emitter.close(); } catch (IOException ignored) {}
    }

    /**
     * 按账户广播：{@code accountId == null} 投给所有订阅者（全局事件）；
     * 否则只投给同一账户的订阅者。
     *
     * <p>不做"发给所有人再由客户端过滤"：那等于把其他账户的业务事件写到了
     * 不该看到它的连接上。有界队列 offer，绝不阻塞发布线程；溢出丢弃。
     */
    public void broadcast(String accountId, String sse) {
        boolean global = accountId == null || accountId.isBlank();
        for (var client : clients.values()) {
            if (global || accountId.equals(client.accountId)) {
                client.queue.offer(sse);
            }
        }
    }

    /**
     * 只发给单个客户端（如 connected 握手）；未注册的 emitter 不投递。
     *
     * <p>不校验账户：调用方必须是从该连接自己的 handler 里拿到 emitter。
     */
    public void send(SseEmitter emitter, String sse) {
        var client = clients.get(emitter);
        if (client != null) client.queue.offer(sse);
    }

    /**
     * 显式注销（连接关闭时）— 先清队列再放哨兵，保证队满时哨兵仍能入队、
     * 消费者必然退出（旧实现纯 offer，死客户端队满时注销静默丢失致线程泄漏）。
     */
    public void unregister(SseEmitter emitter) {
        var client = clients.get(emitter);
        if (client != null) detach(emitter, client);
    }

    /** 客户端是否仍注册（供连接线程自检退出 — 修复断线后心跳线程泄漏）。 */
    public boolean isRegistered(SseEmitter emitter) {
        return clients.containsKey(emitter);
    }

    /** 当前连接数。 */
    public int size() { return clients.size(); }

    @Override
    public void close() {
        for (var entry : java.util.List.copyOf(clients.entrySet())) {
            detach(entry.getKey(), entry.getValue());
        }
        clients.clear();
    }
}
