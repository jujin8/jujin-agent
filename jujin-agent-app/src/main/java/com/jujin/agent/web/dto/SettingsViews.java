package com.jujin.agent.web.dto;

import java.util.List;

/**
 * 设置页「API 密钥」的响应 DTO。
 *
 * <p>**没有 value 字段**：已经配置的密钥只给来源与掩码（前后各 4 位）。
 * 页面要修改就整条重填，读取接口永远拿不到完整密钥。
 *
 * <p>`restartRequired` 恒为 true：这些值都在构造期注入，保存只写 config.json，
 * 不假装热更新。`source` 说明当前**生效**的层（-D / 环境变量 / FREEWAY_ / config.json），
 * 页面据此提醒"你改了文件但被环境变量盖住"。
 */
public final class SettingsViews {

    private SettingsViews() {}

    /** 一个密钥的当前状态（掩码 + 来源）。 */
    public record KeyField(String key, String label, String usage, String requiredFor,
                           String hint, boolean configured, String source, String masked) {}

    /** `GET /api/settings/keys`。 */
    public record KeyStatus(String configPath, boolean restartRequired, List<KeyField> fields) {}

    /** `PUT /api/settings/keys`：写入结果 + 最新状态。 */
    public record KeysSaved(boolean saved, boolean restartRequired, String configPath,
                            List<KeyField> fields) {}
}
