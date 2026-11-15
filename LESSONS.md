# 工程教训

> 记录那些“当时看起来合理、后来证明会制造长期债务”的决定。每条教训都要能落到下一次变更的检查项上。

---

## L001：架构变更确认后，必须同步删除退场路径，并设定截止条件

**日期**：2026-11-15

**背景**：目标架构收敛为 `App → Nginx → BFF → Agent → Provider` 后，`jujin-gateway`
被明确移出架构，但代码里仍保留了 gateway token 兼容路径：BFF 还能签发
`gateway-token`，Agent 仍会优先使用 gateway token，`LlmGateFilter` 仍把
BFF URL + internal key 当作 LLM 就绪条件。文档写的是“迁移完成前有效”，没有负责人、
没有截止时间、没有退场验收，于是这条路径一直留到单独提出清理才被删除。

**后果**：

- 架构文档和运行代码长期不一致；
- 可选回退路径让所有测试继续通过，没有任何失败信号逼着删除；
- 更危险的是，它掩盖了 Cloud Agent 没有正式配置 `LLM_API_KEY` 的事实，
  删除 Gateway 后才暴露出来；
- 增加了死代码、旧配置和错误的安全/运维预期。

**规则**：

1. **架构确认即退场开始**：架构变更一旦确认移除某个组件，同一次变更必须删除
   它的代码路径、HTTP 端点、配置项、环境变量、测试入口和文档入口。
2. **不允许无期限兼容**：确实需要兼容窗口时，必须同时写明：
   - 负责人；
   - 截止日期；
   - 退场验收命令；
   - 防复活断言。
   没有这四项，就不能以“迁移完成前有效”为理由保留。
3. **同一次变更闭环**：不要只改 `docs/architecture.md` 就把删除留成“下一步”；
   跨仓库的组件（如 BFF + Agent）应在同一组 PR 里完成，或明确拆分顺序和验收点。
   架构文档只能描述已落地或已排期的事实，不能把目标写成现状。
4. **退场后加护栏**：把退场符号加入 `scripts/check-retired.sh`，让旧分支、旧配置
   或后来的人无法静默复活它。
5. **清理必须验证“功能依赖为零”**：主代码中不得再出现退场符号；历史
   `CHANGELOG` / `refactor-state` 中的记录可以保留，但不能有可执行入口。

**最低验收清单**：

```text
[ ] 代码路径删除
[ ] 路由/端点删除
[ ] 配置项/env 删除
[ ] 测试不再引用
[ ] README/架构/部署文档更新
[ ] check-retired.sh 增加防复活断言
[ ] 主代码 grep 无退场符号
[ ] 双端构建/测试通过
```

**判据**：

> 如果删除这个组件后，构建和测试仍然全绿，但代码里还留着它的入口，
> 那就不是“兼容”，而是“没有完成的迁移”。

**本次落地**：

- `jujin-agent` `a4756bf8`：删除 gateway token 通道；
- `jujin-bff` `20327a5`：删除 BFF gateway-token 端点与配置；
- `jujin-agent` `d85ee4b8`：增加 Token Gateway 退场防复活断言；
- `scripts/check-retired.sh` 覆盖 `GatewayTokenRegistry`、`GatewayTokenContext`、
  `CloudGatewayTokenClient`、`GATEWAY_TOKEN_HEADER`、`BFF_GATEWAY`、`gateway-token`。
