package com.jujin.agent.local.http.dto;

import java.util.List;

/**
 * 设置页「API 密钥」的响应 DTO。
 *
 * <p>**没有 value 字段**：已经配置的密钥只给来源与掩码（前后各 4 位）。
 * 页面要修改就整条重填，读取接口永远拿不到完整密钥。
 *
 * <p>两类行用 `scope` 区分：`global`（共享配置，保存写 config.json，**重启生效**）
 * 与 `account`（当前账户的覆盖值，保存**立即生效**，未配置时回落 global）。
 * `source` 说明当前**生效**的层（-D / 环境变量 / FREEWAY_ / config.json / 当前账户 /
 * 未设置（使用全局）），页面据此提醒"你改了文件但被环境变量盖住"。
 */
public final class SettingsViews {

    private SettingsViews() {}

    /**
     * 一个配置项的当前状态。
     *
     * @param secret 是否敏感；true 时只有 masked，value 为空
     * @param value  非密钥字段的当前明文；密钥恒为空
     */
    public record KeyField(String key, String label, String usage, String requiredFor,
                           String hint, String scope, boolean secret, boolean configured,
                           String source, String value, String masked, boolean immediate) {}

    /** `GET /api/settings/keys`。 */
    public record KeyStatus(String configPath, String accountId, boolean cloud,
                            boolean restartRequired, List<KeyField> fields) {}

    /** `PUT /api/settings/keys`：写入结果 + 最新状态。 */
    public record KeysSaved(boolean saved, boolean restartRequired, String configPath,
                            String accountId, String scope, List<KeyField> fields) {}
}
