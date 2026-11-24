package com.jujin.agent.runtime.config;

/**
 * 运行形态判定 —— local（个人单机）/ cloud（企业集群）。
 *
 * <p>只认 {@code agent.profile} 系统属性：{@code CloudApp} 在容器启动前设置
 * {@code "cloud"}，本地 {@code AgentApp} 不设置。把判断收在一处，避免
 * {@code ApiKeyStore}、{@code DataBackfillService} 和 setup 访问守卫各写一份
 * 字符串比较后逐渐漂移。
 */
public final class LocalProfile {

    public static final String PROPERTY = "agent.profile";
    public static final String CLOUD = "cloud";

    private LocalProfile() {}

    public static boolean isCloud() {
        return CLOUD.equalsIgnoreCase(System.getProperty(PROPERTY));
    }

    public static boolean isLocal() {
        return !isCloud();
    }
}
