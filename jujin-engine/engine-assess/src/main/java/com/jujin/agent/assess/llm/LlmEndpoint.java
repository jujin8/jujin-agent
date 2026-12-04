package com.jujin.agent.assess.llm;

/**
 * 一档 LLM 调用的生效端点。
 *
 * @param baseUrl   主网关（已 trim；空串表示未配置）
 * @param backupUrl 备用网关；null/空表示没有
 * @param model     模型 id
 */
public record LlmEndpoint(String baseUrl, String backupUrl, String model) {}
