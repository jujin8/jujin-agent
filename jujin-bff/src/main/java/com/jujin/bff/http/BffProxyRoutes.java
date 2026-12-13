package com.jujin.bff.http;

import java.util.List;

/**
 * BFF → Agent 的代理白名单（deny-by-default）。
 *
 * <p><b>白名单是唯一可达面</b>：{@link #ALLOWED} 之外的任何 {@code /bff/v1/**} 一律 404，
 * 不会透传到 Agent。新增 Agent 路由**不会**自动暴露，必须显式加进本表，
 * 并由 {@code scripts/check-contracts.py} 校验它确实存在于 cloud-internal 契约中。
 *
 * <p>本表由 {@code CloudClientHttpModule} + {@code CloudInternalHttpModule} 的路由导出，
 * 减去 {@link #DENIED}（运维/全局端点）。模板段如 {@code {id}} 匹配任意非空段。
 */
public final class BffProxyRoutes {

    public record Entry(String method, String path) {}

    /**
     * 运维/全局端点：账号用户一律不可达；只在私网由运维直连 Agent。
     *
     * <p>返回 404（而不是 403）—— 不暴露“这个端点存在但你没权限”，避免端点枚举。
     */
    public static final List<Entry> DENIED = List.of(
            new Entry("GET", "/internal/v1/scheduler"),
            new Entry("GET", "/internal/v1/scheduler/status"),
            new Entry("POST", "/internal/v1/scheduler/{id}/run"),
            new Entry("GET", "/internal/v1/scheduler/{id}/status"),
            new Entry("GET", "/internal/v1/metrics"),
            new Entry("GET", "/internal/v1/metrics/llm"),
            new Entry("GET", "/internal/v1/metrics/debate"),
            new Entry("GET", "/internal/v1/metrics/storage"),
            new Entry("GET", "/internal/v1/health/all")
    );

    /** 客户端面：聊天/会话/行情/自选/报告/调度 CRUD 等，见类注释的生成口径。 */
    public static final List<Entry> ALLOWED = List.of(
            new Entry("GET", "/internal/v1/abilities"),
            new Entry("GET", "/internal/v1/abilities/{id}/tools"),
            new Entry("DELETE", "/internal/v1/alerts"),
            new Entry("GET", "/internal/v1/alerts"),
            new Entry("POST", "/internal/v1/alerts"),
            new Entry("GET", "/internal/v1/analysis/batch/status"),
            new Entry("GET", "/internal/v1/analysis/batch/{market}"),
            new Entry("GET", "/internal/v1/analysis/health"),
            new Entry("GET", "/internal/v1/analysis/history"),
            new Entry("GET", "/internal/v1/analysis/latest"),
            new Entry("GET", "/internal/v1/analysis/stats"),
            new Entry("GET", "/internal/v1/analysis/{code}"),
            new Entry("GET", "/internal/v1/analysis/{code}/history"),
            new Entry("GET", "/internal/v1/analysis/{code}/latest"),
            new Entry("GET", "/internal/v1/analysis/{code}/report"),
            new Entry("POST", "/internal/v1/analysis/{code}/rerun"),
            new Entry("GET", "/internal/v1/analysis/{code}/stream"),
            new Entry("GET", "/internal/v1/analysis/{code}/trend"),
            new Entry("GET", "/internal/v1/billing/turns/{sessionId}/{turnId}"),
            new Entry("POST", "/internal/v1/chat"),
            new Entry("POST", "/internal/v1/chat/async"),
            new Entry("GET", "/internal/v1/chat/history"),
            new Entry("DELETE", "/internal/v1/chat/session"),
            new Entry("DELETE", "/internal/v1/chat/session/permanent"),
            new Entry("POST", "/internal/v1/chat/session/restore"),
            new Entry("POST", "/internal/v1/chat/stream"),
            new Entry("GET", "/internal/v1/cn/indicator/{code}/{name}"),
            new Entry("GET", "/internal/v1/commands"),
            new Entry("GET", "/internal/v1/commands/audit"),
            new Entry("POST", "/internal/v1/commands/{id}"),
            new Entry("GET", "/internal/v1/compare"),
            new Entry("GET", "/internal/v1/content-index/documents/export"),
            new Entry("GET", "/internal/v1/content-index/repairs"),
            new Entry("GET", "/internal/v1/content-index/reports/export"),
            new Entry("GET", "/internal/v1/dag"),
            new Entry("GET", "/internal/v1/data/freshness"),
            new Entry("GET", "/internal/v1/data/sources"),
            new Entry("GET", "/internal/v1/data/stats"),
            new Entry("GET", "/internal/v1/datafeed"),
            new Entry("GET", "/internal/v1/diagnose/{code}"),
            new Entry("GET", "/internal/v1/diagnose/{code}/stream"),
            new Entry("GET", "/internal/v1/events/stream"),
            new Entry("GET", "/internal/v1/ledger/pending"),
            new Entry("GET", "/internal/v1/ledger/roles"),
            new Entry("GET", "/internal/v1/ledger/stats"),
            new Entry("GET", "/internal/v1/memory"),
            new Entry("DELETE", "/internal/v1/memory/{code}"),
            new Entry("GET", "/internal/v1/memory/{code}"),
            new Entry("POST", "/internal/v1/memory/{code}/reflect"),
            new Entry("GET", "/internal/v1/metrics/invalidation"),
            new Entry("GET", "/internal/v1/metrics/tool-freshness"),
            new Entry("GET", "/internal/v1/playbook"),
            new Entry("POST", "/internal/v1/playbook/generate"),
            new Entry("POST", "/internal/v1/playbook/{id}/activate"),
            new Entry("POST", "/internal/v1/playbook/{id}/retire"),
            new Entry("POST", "/internal/v1/playbook/{id}/verify"),
            new Entry("GET", "/internal/v1/pm/{style}"),
            new Entry("GET", "/internal/v1/portfolio"),
            new Entry("GET", "/internal/v1/profile"),
            new Entry("PUT", "/internal/v1/profile"),
            new Entry("GET", "/internal/v1/pulse/{code}"),
            new Entry("GET", "/internal/v1/quote/{code}"),
            new Entry("GET", "/internal/v1/quote/{code}/kline"),
            new Entry("GET", "/internal/v1/quotes/batch"),
            new Entry("GET", "/internal/v1/reports"),
            new Entry("GET", "/internal/v1/reports/{id}"),
            new Entry("GET", "/internal/v1/roles"),
            new Entry("GET", "/internal/v1/runs/{id}"),
            new Entry("POST", "/internal/v1/runs/{id}/cancel"),
            new Entry("GET", "/internal/v1/schedules"),
            new Entry("POST", "/internal/v1/schedules"),
            new Entry("DELETE", "/internal/v1/schedules/{id}"),
            new Entry("POST", "/internal/v1/schedules/{id}/pause"),
            new Entry("POST", "/internal/v1/schedules/{id}/resume"),
            new Entry("POST", "/internal/v1/schedules/{id}/run"),
            new Entry("GET", "/internal/v1/schedules/{id}/runs"),
            new Entry("GET", "/internal/v1/search"),
            new Entry("GET", "/internal/v1/sectors/acceleration"),
            new Entry("GET", "/internal/v1/sectors/trend"),
            new Entry("GET", "/internal/v1/sentiment/{market}"),
            new Entry("GET", "/internal/v1/sessions"),
            new Entry("POST", "/internal/v1/sessions/{id}/approvals"),
            new Entry("GET", "/internal/v1/sessions/{id}/approvals/pending"),
            new Entry("POST", "/internal/v1/sessions/{id}/approvals/{approvalId}/decide"),
            new Entry("POST", "/internal/v1/sessions/{id}/continue"),
            new Entry("GET", "/internal/v1/sessions/{id}/events"),
            new Entry("POST", "/internal/v1/sessions/{id}/interrupt"),
            new Entry("GET", "/internal/v1/sessions/{id}/questions"),
            new Entry("POST", "/internal/v1/sessions/{id}/questions/{questionId}/answer"),
            new Entry("POST", "/internal/v1/sessions/{id}/questions/{questionId}/withdraw"),
            new Entry("POST", "/internal/v1/sessions/{id}/rewind"),
            new Entry("GET", "/internal/v1/sessions/{id}/status"),
            new Entry("POST", "/internal/v1/sessions/{id}/steer"),
            new Entry("GET", "/internal/v1/watch"),
            new Entry("GET", "/internal/v1/watchlist/overview/{market}"),
            new Entry("GET", "/internal/v1/watchlist/{market}"),
            new Entry("POST", "/internal/v1/watchlist/{market}")
    );

    private BffProxyRoutes() {}

    /** 是否允许把该 Agent 路径（{@code /internal/v1/…}）代理给已登录账号。 */
    public static boolean permits(String method, String path) {
        if (method == null || path == null) return false;
        for (var entry : ALLOWED) {
            if (matches(entry, method, path)) return true;
        }
        return false;
    }

    private static boolean matches(Entry entry, String method, String path) {
        if (!entry.method().equalsIgnoreCase(method)) return false;
        String[] want = entry.path().split("/", -1);
        String[] got = path.split("/", -1);
        if (want.length != got.length) return false;
        for (int i = 0; i < want.length; i++) {
            String segment = want[i];
            if (segment.startsWith("{") && segment.endsWith("}")) {
                if (got[i].isEmpty()) return false;
            } else if (!segment.equals(got[i])) {
                return false;
            }
        }
        return true;
    }
}
