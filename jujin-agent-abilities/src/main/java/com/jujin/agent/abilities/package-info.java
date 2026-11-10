/**
 * 能力层（tools）—— agent **能做的事**，按领域分包。
 *
 * <p>一个 ability 类 = 一组同域工具（参照 solon-ai 的 {@code AbsTool}：一个类里多个
 * {@code @ToolMapping} 方法，一起暴露成多个工具）。**不是"一个 ability 一个工具"**。
 *
 * <table>
 *   <tr><th>包</th><th>工具</th><th>成本</th></tr>
 *   <tr><td>{@link com.jujin.agent.abilities.market}</td><td>get_quote · search_news · search_stock · watchlist 三件</td><td>FREE</td></tr>
 *   <tr><td>{@link com.jujin.agent.abilities.web}</td><td>web_fetch · web_search · doc_search</td><td>FREE</td></tr>
 *   <tr><td>{@link com.jujin.agent.abilities.document}</td><td>list_inbox · read_document</td><td>FREE</td></tr>
 *   <tr><td>{@link com.jujin.agent.abilities.report}</td><td>write_report · save_report</td><td>FREE</td></tr>
 *   <tr><td>{@link com.jujin.agent.abilities.diagnosis}</td><td>deep_diagnosis（light/full）</td><td>HEAVY</td></tr>
 *   <tr><td>{@link com.jujin.agent.abilities.portfolio}</td><td>portfolio_risk · holding_review</td><td>FREE / HEAVY</td></tr>
 * </table>
 *
 * <p><b>不属于本包的东西</b>：{@code ShadowRunner}（对照实验）、事件推送 ——
 * 它们是**外壳层**（`jujin-agent-harness`）的机制，模型不会把它们当能力调。
 *（{@code run_script} 曾在此列：它让模型写 JS 把工具串起来。2026-11-08 删除 ——
 *  串联本来就能由模型直接多次调用工具完成，不需要一门中间语言；详见 CHANGELOG。）
 *
 * <p><b>纪律</b>：本包不得依赖 {@code harness}、{@code web}；工具实现里不许出现
 * "这次调用是 shadow 还是正式"这类判断。
 */
package com.jujin.agent.abilities;
