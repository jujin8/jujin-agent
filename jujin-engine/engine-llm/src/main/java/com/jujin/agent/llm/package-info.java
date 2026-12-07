/**
 * LLM 模型层 —— 客户端、传输、路由、健康、用量、模型版本与 AgentModel 协议适配。
 *
 * <p><b>边界</b>：本模块不包含资产分析、提示词正文与诊断编排；这些属于
 * {@code engine-assess}。依赖方向固定为 {@code engine-assess → engine-llm}，
 * 反向不得出现（由 {@code scripts/check-cycles.sh} 在 {@code mvn verify} 时断言）。
 *
 * <p>对外只暴露模型能力：一次调用要什么、返回什么、用掉多少、模型标识是什么；
 * "这次调用用来分析哪只股票"由上层决定。
 */
package com.jujin.agent.llm;
