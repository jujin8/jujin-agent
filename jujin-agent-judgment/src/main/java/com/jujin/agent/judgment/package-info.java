/**
 * 判断的**闭环** —— 这个 agent 的价值不在"说了什么"，而在"说过的后来怎样"。
 *
 * <table>
 *   <tr><th>环节</th><th>类</th><th>回答什么问题</th></tr>
 *   <tr><td>回填（结算）</td><td>{@code LedgerBackfill}</td>
 *       <td>到期的判断兑现了没有：涨跌幅 / 超额 / 最大不利偏移 / 各角色方向对不对</td></tr>
 *   <tr><td>履历</td><td>{@code LedgerStats}</td>
 *       <td>整体胜率、样本量、按来源/风格的表现</td></tr>
 *   <tr><td>校准</td><td>{@code ConfidenceCalibrator}</td>
 *       <td>自评置信度 vs 实际命中率：说八成的那些，真的对了八成吗</td></tr>
 *   <tr><td>沉淀</td><td>{@code PlaybookGenerator}</td>
 *       <td>哪几类判断反复出错/反复对 → 提炼成心法条目，供后续提示词注入</td></tr>
 * </table>
 *
 * <h2>为什么单独成模块</h2>
 * 这四个环节原先分居三处：{@code abilities.support.ledger}（回填/统计/心法）、
 * {@code assess.profile}（校准）、以及各处的零散统计。谁都能改，谁都不负责闭环 ——
 * 而它们改的是**同一个东西的定义**："这个判断算不算对"。
 * 一次口径漂移（比如把未到期的当 0 收益）会同时污染胜率、校准曲线和心法条目。
 *
 * <h2>依赖方向</h2>
 * 只认<b>端口与账本</b>：{@code storage}（读写契约）/ {@code ledger}（归因与决策账本）/
 * {@code quant}（策略持仓周期，回填 horizon 来自它）。
 * <b>不依赖</b> {@code assess} / {@code abilities} / {@code harness} / {@code app} ——
 * 由 {@code scripts/check-retired.sh} 的层断言钉住。
 *
 * <p><b>一处刻意的例外</b>：{@code assess.profile.PmProfile}（"这位 PM 说过什么、后来怎样"）
 * 仍留在 assess —— 它的档案要带流派配置 {@code InvestStyleProfile}，那是 assess 的词汇；
 * 把它搬过来会让 judgment 反向依赖 assess。方向是 {@code assess → judgment}（消费校准与统计），
 * 不是一个模块两个主人。
 *
 * <h2>三条口径（这些数字被用来判断"准不准"，所以必须先说清）</h2>
 * <ul>
 *   <li>未回填的判断不进胜率（诊断当天不可能知道未来收益，null 当 0 = 把刚下的判断算成零收益）；</li>
 *   <li>胜率按**方向**算（BUY 看正收益、SELL 看负收益，HOLD 无可证伪方向，不计入）；</li>
 *   <li>样本不足不给百分比（见 {@code PmProfile.MIN_SAMPLES_FOR_HIT_RATE} 与
 *       {@code ConfidenceCalibrator.MIN_SAMPLES}）。</li>
 * </ul>
 */
package com.jujin.agent.judgment;
