package com.jujin.agent.runtime.naming;

import java.util.regex.Pattern;

/**
 * 工具名与角色 ID 的统一命名规则。
 *
 * <p><b>为什么放在注册边界而不是只写文档</b>：名字会进入模型工具表、提示词、账本和
 * 历史数据；驼峰一旦混进来，大小写不同的两个名字在下游看起来就是两个工具/两个角色。
 * 这里在注册时拒绝，避免问题到运行期才以“工具不存在”或“角色不认识”的形式暴露。
 *
 * <p>规则：
 * <ul>
 *   <li>只允许 {@code lower_snake_case}：小写字母、数字、下划线；</li>
 *   <li>每段必须以小写字母或数字开头，段之间只能有一个下划线，不能以下划线结尾；</li>
 *   <li>工具名不加 {@code tool_} 前缀——工具集合本身就是命名空间；</li>
 *   <li>角色 ID 必须带分类前缀，例如 {@code analyst_technical}、{@code analyst_fundamentals}。</li>
 * </ul>
 */
public final class NamingRules {

    /** 最长 64 字符；避免名字本身变成提示词噪声，也便于日志与 UI 展示。 */
    public static final int MAX_LENGTH = 64;

    /**
     * 允许单段（工具名可以是 {@code search}），但禁止空段、连续下划线和尾随下划线。
     * 例如 {@code search_news}、{@code get_market_data}、{@code a} 合法；
     * {@code searchNews}、{@code search-news}、{@code search__news}、{@code _search} 非法。
     */
    private static final Pattern SEGMENTED = Pattern.compile("[a-z][a-z0-9]*(?:_[a-z0-9]+)*");

    private NamingRules() { }

    /** 校验工具名；不合法直接抛 {@link IllegalArgumentException}。 */
    public static void requireToolName(String name) {
        requireSegmented(name, "工具名");
        if (name.startsWith("tool_")) {
            throw new IllegalArgumentException(
                "工具名不要加 tool_ 前缀（工具集合已是命名空间）: " + name);
        }
    }

    /** 校验角色/演员 ID：允许单段（如 manager、pm），但禁止旧 role_ 前缀。 */
    public static void requireActorName(String id) {
        requireSegmented(id, "角色 ID");
        if (id.startsWith("role_")) {
            throw new IllegalArgumentException(
                "旧 role_ 前缀只能用于读取历史数据，不能注册新角色: " + id);
        }
    }

    /** 校验分析师角色 ID：在 actor 规则之上要求分类前缀。 */
    public static void requireRoleName(String role) {
        requireActorName(role);
        if (role.indexOf('_') < 0) {
            throw new IllegalArgumentException(
                "分析师角色 ID 必须带分类前缀（如 analyst_technical / analyst_fundamentals）: " + role);
        }
    }

    private static void requireSegmented(String value, String kind) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(kind + "不得为空");
        }
        if (value.length() > MAX_LENGTH) {
            throw new IllegalArgumentException(
                kind + "最长 " + MAX_LENGTH + " 字符: " + value);
        }
        if (!SEGMENTED.matcher(value).matches()) {
            throw new IllegalArgumentException(
                kind + "必须是 lower_snake_case（小写字母/数字/下划线，"
                    + "不能有空段或尾随下划线）: " + value);
        }
    }
}
