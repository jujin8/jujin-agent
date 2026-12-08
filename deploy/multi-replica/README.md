# 多进程双副本 + LB 冒烟

> 目的：用 **两个 BFF 进程 + 两个 cloud Agent 进程 + 两层 Nginx 静态 LB** 跑通
> `Nginx → BFF → Agent → Provider`，验证负载均衡、共享钱包、共享会话事件都正常。
> 不启用 Fleet / 服务注册中心。

## 1. 拓扑

```text
测试客户端 :18080
   │
   ▼
Nginx front
   │ upstream bff
   ├── BFF A :18081 ─┐
   └── BFF B :18091 ─┤
                     │ BFF_AGENT_URL=http://127.0.0.1:18083
                     ▼
                  Nginx internal :18083
                     │ upstream agent
                     ├── Agent A :18082
                     └── Agent B :18092
                           │
                           ▼
                     LLM / 行情 Provider
```

BFF 和 Agent 共享 PostgreSQL：BFF 用 `bff` schema，Agent 用 cloud schema；
会话事件、租约、队列、对象内容都在数据库，因此两个 Agent 看到同一条会话。

## 2. 前置条件

- 本机 PostgreSQL（默认 `jujin8`，BFF schema 已创建、Agent schema 已初始化）；
- 已构建 `jujin-agent` 和 `jujin-bff`；
- `~/.jujin-agent/cloud-agent.env` 有 LLM 配置；
- `nginx`、`curl`、`python3`。

**启动顺序很重要**：BFF 和 Agent 都用 `_migrations` 锁做 schema 迁移。
两个实例同时冷启动时，后一个会报：

```text
Cannot acquire migration lock — another instance may be running migrations
```

先启动 A 并等 `/healthz` 通过，再启动 B。

## 3. 启动双副本

以下命令使用临时目录 `/tmp/jujin-multi`；端口可按环境替换。

```bash
export JJ_DATA=/Users/dzb/Projects/jujin-agent-data/data
set -a; . ~/.jujin-agent/cloud-agent.env; set +a

export BFF_DB_URL='jdbc:postgresql://127.0.0.1:5432/jujin8?currentSchema=bff'
export BFF_DB_USERNAME=dzb
export BFF_DB_PASSWORD=root
export BFF_USER_JWT_SECRET="$(openssl rand -hex 32)"
export BFF_AGENT_JWT_SECRET="$JJ_CLOUD_JWT_SECRET"   # 必须与 Agent 一致
export BFF_AGENT_JWT_ISSUER='jujin-bff'
export BFF_AGENT_JWT_AUDIENCE='jujin-agent'
export BFF_AGENT_URL='http://127.0.0.1:18083'
```

### BFF A / B

```bash
mkdir -p /tmp/jujin-multi/logs
cd /Users/dzb/Projects/jujin-agent
BFF_PORT=18081 java -jar jujin-bff/target/jujin-bff-0.1.12.jar \
  > /tmp/jujin-multi/bff-a.log 2>&1 &
# 等 A 健康
for i in $(seq 1 30); do curl -sf http://127.0.0.1:18081/healthz && break; sleep .5; done

BFF_PORT=18091 java -jar jujin-bff/target/jujin-bff-0.1.12.jar \
  > /tmp/jujin-multi/bff-b.log 2>&1 &
for i in $(seq 1 30); do curl -sf http://127.0.0.1:18091/healthz && break; sleep .5; done
```

### Agent A / B

```bash
cd /Users/dzb/Projects/jujin-agent
export FREEWAY_DATA_WARMUP_SKIP=true
# 调度默认 auto：两个副本自动选主，只有 leader 启动基础设施任务
mvn -o -pl jujin-cloud/cloud-http exec:java \
  -Dexec.mainClass=com.jujin.agent.cloud.http.CloudApp \
  -Dfreeway.http.server.port=18082 \
  > /tmp/jujin-multi/agent-a.log 2>&1 &
for i in $(seq 1 120); do curl -sf http://127.0.0.1:18082/healthz && break; sleep 1; done

# 同样默认 auto；standby 每 10s 尝试接管
mvn -o -pl jujin-cloud/cloud-http exec:java \
  -Dexec.mainClass=com.jujin.agent.cloud.http.CloudApp \
  -Dfreeway.http.server.port=18092 \
  > /tmp/jujin-multi/agent-b.log 2>&1 &
for i in $(seq 1 120); do curl -sf http://127.0.0.1:18092/healthz && break; sleep 1; done
```

> Agent 的 `JJ_CLOUD_JWT_SECRET` 必须等于 BFF 的 `BFF_AGENT_JWT_SECRET`；
> `BFF_AGENT_URL` 必须指向 Nginx internal `18083`，不能直接写单个 Agent。

### Nginx

```bash
mkdir -p /tmp/jujin-multi/nginx/logs
nginx -p /tmp/jujin-multi/nginx \
  -c /Users/dzb/Projects/jujin-agent/deploy/multi-replica/nginx.conf
curl -s http://127.0.0.1:18080/healthz
```

## 4. 用例

### 4.1 BFF 负载均衡

注册一个唯一用户，随后通过 **front Nginx** 连续查余额 6 次：

```bash
EMAIL="multi-lb-$(date +%s)@example.test"
curl -s -X POST http://127.0.0.1:18080/v1/auth/register \
  -H 'Content-Type: application/json' \
  -d "{\"email\":\"$EMAIL\",\"password\":\"test-password-123\",\"displayName\":\"LB Test\"}" \
  > /tmp/jujin-multi/register.json

# 用 python3 从 register.json 取 accessToken / accountId
ACCESS_TOKEN=$(python3 -c 'import json;print(json.load(open("/tmp/jujin-multi/register.json"))["accessToken"])')
ACCOUNT_ID=$(python3 -c 'import json;print(json.load(open("/tmp/jujin-multi/register.json"))["accounts"][0]["id"])')
USER_ID=$(python3 -c 'import json;print(json.load(open("/tmp/jujin-multi/register.json"))["user"]["id"])')
```

通过 BFF A 的内部充值为账户加 1.00，然后通过 front Nginx 查余额：

```bash
curl -s -X POST http://127.0.0.1:18081/internal/v1/billing/topup \
  -H "X-BFF-Internal-Key: $BFF_INTERNAL_KEY" \
  -H 'Content-Type: application/json' \
  -d "{\"userId\":\"$USER_ID\",\"amount\":1.00}"

for i in 1 2 3 4 5 6; do
  curl -s http://127.0.0.1:18080/v1/billing/balance \
    -H "Authorization: Bearer $ACCESS_TOKEN"; echo
done
```

**期望**：

- 6 次余额都是 `1.000000`；
- `grep 'upstream=127.0.0.1:1808' /tmp/jujin-multi/nginx/logs/front.log`
  能看到 `18081` 与 `18091` 交替出现；
- 证明 BFF 无本地钱包状态，余额来自共享 PostgreSQL。

### 4.2 基础设施调度开关

启动后确认只有 A 注册了基础设施任务：

```bash
grep -c 'ScheduleManager starting' /tmp/jujin-multi/agent-a.log  # 期望 1
grep -c 'ScheduleManager starting' /tmp/jujin-multi/agent-b.log  # 期望 0
```

### 4.3 Agent 负载均衡 + 跨副本会话

用同一个 `sessionId` 连续发两轮聊天（SSE）：

```bash
for i in 1 2; do
  curl -sN -m 120 -X POST http://127.0.0.1:18080/v1/chat \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H 'Content-Type: application/json' \
    -H 'Accept: text/event-stream' \
    -d "{\"message\":\"只回复：SHARED-$i\",\"accountId\":\"$ACCOUNT_ID\",\"sessionId\":\"lb-shared\"}" \
    | tee /tmp/jujin-multi/shared-$i.sse
 done
```

**期望**：

- 两轮都出现 `event: turn_start` 与 `event: turn_end`；
- `grep 'internal/v1/chat/stream' /tmp/jujin-multi/nginx/logs/agent-lb.log`
  能看到 `18082` 与 `18092` 都出现过；
- 通过 BFF 签发 agent token，再经 internal LB 读会话历史：

```bash
curl -s -X POST \
  http://127.0.0.1:18080/v1/accounts/$ACCOUNT_ID/agent-token \
  -H "Authorization: Bearer $ACCESS_TOKEN" > /tmp/jujin-multi/agent-token.json
AGENT_TOKEN=$(python3 -c 'import json;print(json.load(open("/tmp/jujin-multi/agent-token.json"))["token"])')

curl -sN -m 3 \
  "http://127.0.0.1:18083/internal/v1/sessions/lb-shared/events?after=0" \
  -H "Authorization: Bearer $AGENT_TOKEN"
```

**期望**：历史里同时有 `SHARED-1` 和 `SHARED-2`，且分别带两个 `turnId`；
证明两轮即使落在不同 Agent，也共享同一份会话事件。

## 5. 本机实测记录（2026-11-16）

- BFF front 访问日志交替：`upstream=127.0.0.1:18081` / `18091`；
- Agent internal 日志交替：`upstream=127.0.0.1:18082` / `18092`；
- 4 轮独立会话聊天均 `200`，SSE 完整 `turn_start → content_block_delta → turn_end`；
- 两轮 `lb-shared` 落在不同 Agent，通过 internal LB 读历史同时看到 `SHARED-1/2`；
- 通过 BFF A 充值 1.00 后，经 front BFF A/B 查询余额均为 `1.000000`。

## 6. 已知问题 / 运维要求

1. **迁移必须串行**：BFF/Agent 同时冷启动会撞迁移锁；先起一个、健康后再起第二个，
   或用预迁移步骤。生产滚动升级也应遵循。
2. **Agent 基础设施 scheduler 自动选主**：两个副本共用 `cloud_scheduler_lease`，
   只有 leader 启动 `ScheduleManager`；leader 挂掉后 standby 在 TTL（默认 30s）内接管。
   任务级锁 `cloud_scheduler_job_lock` 防止 leader 切换窗口重复执行 collect/batch。
   用 `curl -s http://127.0.0.1:18082/api/scheduler` 与 `18092` 对比 `leader`/`owner`，
   并用 `recentRuns` 确认跨副本 run 账本；`AGENT_SCHEDULER_ENABLED=false` 仍可让
   某副本永不成为 leader（灰度/隔离），但不再是多副本的必需配置。
   `ScheduleLoop` 的用户定时任务有数据库租约，不受此开关影响；生产部署应运行
   独立 `CloudRunnerApp` 承载 durable `diagnosis.full` 和定时任务；本 HTTP SSE 冒烟只验证 Cloud HTTP。
3. BFF `BillingMaintenance` 每个进程都会启动；当前对账按 `turnId`/订单幂等，
   但多副本仍应观察日志与数据库状态。
4. 本配置是 HTTP 冒烟，不含 TLS/真实公网入口；生产入口用
   `deploy/nginx/jujin.conf`，或把同一 upstream/SSE 规则套到生产 Nginx。
5. 测试会写 BFF 用户/钱包和 Agent `lb-*` 会话；用测试专用数据库或按脚本清理。

## 7. 清理

```bash
nginx -p /tmp/jujin-multi/nginx -c nginx.conf -s quit
pkill -f 'com.jujin.agent.cloud.http.CloudApp'
pkill -f 'com.jujin.agent.cloud.runner.CloudRunnerApp'
pkill -f 'jujin-bff/target/jujin-bff-0.1.12.jar'
rm -rf /tmp/jujin-multi
```

数据库里的测试用户/会话应在测试库清理；不要对生产库直接执行通配删除。
