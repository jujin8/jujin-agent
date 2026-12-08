package com.jujin.agent.local.http.dto;

import java.util.List;
import java.util.Map;

/** 单机首启向导的 HTTP 契约。 */
public final class SetupViews {

    private SetupViews() {}

    public record Status(
        boolean available,
        String profile,
        String accountId,
        Llm llm,
        Data data,
        boolean setupRequired,
        String nextStep
    ) {}

    public record Llm(
        boolean configured,
        String keySource,
        String baseUrl,
        boolean backupConfigured,
        String fastModel,
        String deepModel,
        Health health,
        Map<String, Boolean> verified,
        String attention
    ) {}

    public record Health(String status, long latencyMs, String detail) {}

    public record Data(Backfill backfill, Quote quote, int stockIndexCodes) {}

    public record Backfill(String status, boolean running, int percent,
                           String currentWindow, String updatedAt) {}

    public record Quote(long codes, String latest) {}

    /** POST /api/setup/llm/test 请求体。apiKey 可为空（仅测当前生效网关）。 */
    public record LlmTestRequest(String baseUrl, String fastModel, String deepModel,
                                 String apiKey) {}

    public record LlmTestResponse(boolean ok, List<Check> checks, String message) {}

    public record Check(String tier, String model, boolean ok, int httpStatus,
                        long latencyMs, String finishReason, String errorKind,
                        String message) {}
}
