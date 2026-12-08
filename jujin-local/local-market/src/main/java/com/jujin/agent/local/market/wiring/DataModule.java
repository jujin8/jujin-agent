package com.jujin.agent.local.market.wiring;

import com.jujin.agent.storage.Market;

import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;

/**
 * Market data module — 数据域装配，**只负责顺序，内容在各 {@code *Wiring} 里**。
 *
 * <p>这个类此前是 306 行的单文件清单。按"改它的理由"切成四块：
 *
 * <ul>
 *   <li>{@link StorageWiring} —— 数据根（私有/公开）与各库、账户/自选/归因等存储</li>
 *   <li>{@link MarketWiring} —— 行情侧客户端、采集/回填服务、各类缓存</li>
 *   <li>{@link AdapterWiring} —— 数据源适配器（**顺序 = 降级优先级**）与 topic 缓存</li>
 *   <li>{@link DataRuntimeWiring} —— 启动钩子：预热、补全、关闭刷盘</li>
 * </ul>
 *
 * <p>这样切的好处很实际：C4（存储收尾）只动 {@code StorageWiring}，
 * 换数据源只动 {@code AdapterWiring}，加定时采集只动 {@code DataRuntimeWiring} ——
 * 三者互不影响，评审时也不用在一份清单里找自己关心的那几行。
 *
 * <p>HTTP 路由已统一迁至 app 模块 {@code com.jujin.agent.local.http.HttpModule}。
 */
public final class DataModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        new StorageWiring().bind(b);
        new MarketWiring().bind(b);
        new AdapterWiring().bind(b);
        new DataRuntimeWiring().bind(b);
    }
}
