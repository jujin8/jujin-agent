package com.jujin.agent.session;

import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;

/**
 * 会话事件流的装配 —— 一个模块**自己管自己的绑定**，不靠上层顺手捎带。
 *
 * <p>2026-11-10 从 `data` 切出来之前，这个绑定挂在
 * `data.wiring.StorageWiring` 里。代价是可测的：`harness`（一轮对话骨架）为了写会话事件，
 * 主源码对 `data` 有 13 处引用，而那意味着把 36 个 HTTP 客户端与 20 个数据源适配器
 * 拖上了编译路径。会话是**平台状态**，不是行情数据，它没有理由跟着采集层走。
 *
 * <p>现在方向是：`session → {runtime, storage}`，`harness → session`，
 * `data` 完全不认识 session。
 */
public final class SessionModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        // 默认可嵌入实现；local/cloud 用 primary 覆盖为 durable repository。
        b.bind(SessionRepository.class).to(InMemorySessionRepository.class);
        // 会话事件流 + 三态（exists / visible / live）
        b.bind(SessionStore.class).to(SessionStore.class);
        b.bind(SessionStorePort.class).to(SessionStore.class);
    }
}
