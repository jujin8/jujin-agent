package com.jujin.agent.storage;

import java.nio.file.Path;

/**
 * 一次启动内解析出来的**三根布局** —— 决策结果 + 决策来源。
 *
 * <p>为什么要有这个类型：{@link StoragePaths} 里的 {@code ROOT}/{@code APP}/{@code DATA}
 * 是 {@code static final}，在类初始化时求值一次，事后既改不了也说不清"为什么是这个目录"。
 * 排查"我设了环境变量但没生效""数据跑到 target/ 里去了"这类问题时，代码里没有任何
 * 可以打印的东西。本类型把决策**变成数据**：谁定的、定了什么，一行日志说得清。
 *
 * <p>本类型<b>不负责迁移</b>——公开数据搬家是 {@code LayoutMigration} 的职责，
 * 它已经带了跨卷检测与临时目录硬防护。这里只管"该用哪个根"。
 *
 * @param home       私有根（账户数据、配置、日志）—— 不可丢
 * @param app        程序根（安装器写、运行时只读）
 * @param data       公开数据根（行情/财报/派生），可重建
 * @param homeSource 私有根是怎么定的
 * @param dataSource 公开数据根是怎么定的
 */
public record StorageLayout(Path home, Path app, Path data,
                            HomeSource homeSource, DataSource dataSource) {

    /** 私有根的来源。 */
    public enum HomeSource {
        /** {@code JJ_HOME} 显式指定。 */
        ENV,
        /** 默认位置 {@code ~/.jujin-agent}（固定，不随版本改名）。 */
        DEFAULT_HOME
    }

    /** 公开数据根的来源。 */
    public enum DataSource {
        /** {@code JJ_DATA} 显式指定 —— 开发阶段把公开数据（实测 18G）放在工程外的标准做法。 */
        ENV,
        /**
         * {@code <程序根>/data} —— 自包含部署的标准位置。
         *
         * <p>"目录是否已经初始化"不是**来源**问题，而是状态问题：它体现在
         * {@link DataRootProbe.Problem.Kind#DATA_ROOT_EMPTY_SHELL} 与
         * {@code DataRootProbe.isInitialized} 上，不该让枚举再多一个值去表达"待初始化"。
         */
        APP_DATA
    }

    /** 日志用的一行摘要 —— 排查路径问题时第一个要看的东西。 */
    public String describe() {
        return "home=" + home + " (" + homeSource + ")"
            + " app=" + app
            + " data=" + data + " (" + dataSource + ")";
    }
}
