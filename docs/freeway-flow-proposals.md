# freeway-flow 增强提案

> 基于 freeway-agent（多阶段 AI 诊股管线）的真实使用经验。
> 所有提案旨在提供通用能力，而非特定于诊股场景。

---

## 1. 类型安全的任务注册

**问题**：`resolveTask` 使用字符串驱动的 switch-case。重命名一个任务需要在两处修改；拼写错误静默返回 `null` → 节点被跳过。

```java
// 当前：字符串耦合
spec.addActivity("market").task("@market");
case "market" -> (c, n) -> marketAnalyst.analyze(c);

// 期望：基于类名，从 IoC 容器自动解析
spec.addActivity(MarketAnalyst.class);
// 框架调用 ctx.container().get(MarketAnalyst.class).analyze(ctx)
```

**通用性**：每个流程应用都有此模式。任务总是可通过名称解析的代码片段——用类名作为名称消除了整类错误。

**设计考量**：
- 任务类实现一个标记接口（如 `FlowTask`），以便框架知道调用哪个方法
- 名称推导：`MarketAnalyst` → `market_analyst`（可配置）
- Lambda 表达式回退到基于字符串的 `task("@name")`

---

## 2. 条件节点

**问题**：可选步骤迫使用户构建不同的图变体，或将 DAG 定义包裹在 if/else 中。

```java
// 当前：围绕可选节点手动接线
if (enableAudit) {
    spec.addActivity("approve").task("@approve").linkAdd("audit");
    spec.addActivity("audit").task("@audit").linkAdd("done");
} else {
    spec.addActivity("approve").linkAdd("done"); // 跳过审核
}

// 期望
spec.addActivity("audit").task("@audit").enabled(enableAudit).linkAdd("done");
spec.addActivity("approve").linkAdd("audit"); // 禁用时自动跳转到 done
```

**通用性**：可选步骤（特性开关、调试模式、条件处理）存在于每一个生产流程中。

**设计考量**：
- 当 `enabled(false)` 时，节点在构建时从图中移除，所有入边被重新连接到节点的出向目标
- `enabled()` 参数可以是布尔值，也可以是 `Supplier<Boolean>` 用于运行时求值（尽管运行时需要不同的机制）

---

## 3. 图组合

**问题**：构建 light/medium/full 三种变体需要复制基础图并手动追加扩展。

```java
// 当前：三个独立的图构建器，基础部分重复
buildLightGraph()  { buildBase(); manager → pm; }
buildMediumGraph() { buildBase(); manager → bull0 → bear0 → pm; }
buildFullGraph()   { buildBase(); manager → bull0 → ... → plan → trader → risk → pm; }

// 期望：基础图 + 扩展
var base = Graph.create("base", s -> {
    s.addStart("s").addActivity("collect").add("process").addEnd("e");
});
var light = base.extend("light", s -> s.after("process").add("pm"));
var full  = base.extend("full", s -> s.after("process").addDebate(3).after("debate").add("pm"));
```

**通用性**：任何有"模式"的应用——试运行、快速扫描、全面审计——都可以从图组合而非复制中受益。

**设计考量**：
- `Graph.extend(name, consumer)` 创建一个新图，共享基础图的节点
- 扩展的 consumer 只收到"边界"节点（基础图中没有出边的节点），以及引用任何基础节点的能力
- 替代方案：`GraphBuilder` 支持 `insertAfter(nodeId, ...)`

---

## 4. 任务生命周期钩子

**问题**：每个任务重复相同的样板代码：发射进度事件、包裹在 try-catch 中、将结果/错误存入 FlowContext。

```java
// 当前：每个任务重复此模式
void myTask(ctx) {
    emitStart();
    try {
        String result = doWork(ctx);
        ctx.put("my_task_result", result);
        emitDone();
    } catch (Exception e) {
        ctx.put("my_task_error", e.getMessage());
        emitError();
    }
}

// 期望：框架提供默认行为，任务只覆盖 doWork()
class MyTask implements FlowTask {
    String node() { return "my_task"; }
    String execute(FlowContext ctx) { return doWork(ctx); }
    // onStart/onDone/onError 在 FlowTask 中有合理的默认实现
}
```

**通用性**：日志、指标、进度跟踪和错误处理是跨领域关注点——每个流程任务都需要它们。

**设计考量**：
- `FlowTask` 接口包含每个生命周期钩子的默认方法
- 默认 `onStart` 在 DEBUG 级别记录日志；默认 `onDone` 将结果存入 `{node}_result` 到 ctx；默认 `onError` 在 WARN 级别记录日志并存储错误
- SSE/进度发射可以通过框架在每个生命周期事件调用的 `TaskListener` 接入
- 向后兼容：不实现 `FlowTask` 的任务按原有方式工作

---

## 优先级

| # | 特性 | 影响 | 工作量 |
|---|------|------|-------|
| 1 | 任务生命周期钩子 | 消除每个任务约 15 行样板代码 | 中等 |
| 2 | 条件节点 | 消除图构建中的 if/else | 小 |
| 3 | 类型安全的任务注册 | 消除字符串耦合错误 | 中等 |
| 4 | 图组合 | 消除图复制 | 大 |
