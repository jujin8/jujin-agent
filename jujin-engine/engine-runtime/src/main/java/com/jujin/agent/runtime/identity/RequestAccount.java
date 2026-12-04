package com.jujin.agent.runtime.identity;

import java.util.Set;
import java.util.UUID;

/**
 * 一次请求的租户身份 —— **只由入口认证层创建**。
 *
 * <p>它不是 {@code AccountContext}：{@code AccountContext} 是数据分区元数据
 * （账户名、默认市场），这里只承载“这次请求是谁、属于哪个账户、请求 id 是什么”。
 * 业务代码不应自己拼一个 RequestAccount，也不接受客户端传 accountId。
 *
 * <p>local profile 的 userId 可以是 {@code local}（没有外部身份但仍有租户作用域）；
 * cloud profile 必须来自 BFF 校验后的内部 token。
 *
 * @param userId    用户身份；local 可为 {@code local}，cloud 必须非空
 * @param accountId 数据分区 / 租户 id，必填
 * @param requestId 请求关联 id；为空时自动生成
 * @param roles     入口层声明的角色；业务只读
 */
public record RequestAccount(String userId, String accountId, String requestId, Set<String> roles) {

    public RequestAccount {
        accountId = requireText(accountId, "accountId");
        userId = blankToNull(userId);
        requestId = blankToNull(requestId);
        if (requestId == null) requestId = UUID.randomUUID().toString();
        roles = roles == null ? Set.of() : Set.copyOf(roles);
    }

    /** local profile 使用的账户作用域：没有外部用户身份。 */
    public static RequestAccount local(String accountId) {
        return new RequestAccount("local", accountId, null, Set.of());
    }

    /** 是否来自本地、未绑定外部身份。 */
    public boolean isLocal() {
        return userId == null || "local".equalsIgnoreCase(userId);
    }

    public boolean hasRole(String role) {
        return role != null && roles.contains(role);
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " 不得为空");
        }
        return value.strip();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
