// 由 scripts/gen-api-types.mjs 从 docs/openapi.json 生成，请勿手改。
// 修改契约请改 ApiContracts.java，再 npm run gen:api。

/** Ability */
export interface Ability {
  id: string;
  name: string;
  description: string;
  whenToUse?: string | null;
  tools: AbilityTool[];
  toolCount: number;
}

/** AbilityDetail */
export interface AbilityDetail {
  id: string;
  name: string;
  description: string;
  tools: AbilityToolDetail[];
}

/** AbilityList */
export interface AbilityList {
  abilities: Ability[];
  abilityCount: number;
  toolCount: number;
  approvalRequired: string[];
}

/** AbilityTool */
export interface AbilityTool {
  name: string;
  description: string;
  whenToUse?: string | null;
  sensitivity: string;
  mayNeedApproval: boolean;
}

/** AbilityToolDetail */
export interface AbilityToolDetail {
  name: string;
  description: string;
  sensitivity: string;
  schema: Record<string, unknown>;
}

/** AccelEntry */
export interface AccelEntry {
  name: string;
  heat: number;
  delta: number;
  trend: string;
  avgChange: number;
  consecutiveDays: number;
}

/** 规则引擎决策；批量评分接口为 null */
export interface AiguRuleView {
  action: string;
  channel: string;
  strength: number;
  stopLoss?: number | null;
  exitExisting: boolean;
  reason: string;
  invalidation: string[];
}

/** 规则优先选股；gate 仅兼容展示，gateApplied=false 表示旧 aiguScore 门槛未参与过滤 */
export interface AiguSelection {
  date: string;
  gate: number;
  weakZone: boolean;
  contextDate?: string | null;
  timingScore?: number | null;
  drawdown60d?: number | null;
  ruleEngine: string;
  gateApplied: boolean;
  considered: number;
  passed: number;
  avoided: number;
  watching: number;
  dataSkipped: number;
  selected: ScoredStock[];
  rejected: ScoredStock[];
}

/** Alert */
export interface Alert {
  code: string;
  name: string;
  targetPrice: number;
  direction: string;
  triggered: boolean;
}

/** AlertAdded */
export interface AlertAdded {
  added: string;
  target: string;
}

/** AlertRemoved */
export interface AlertRemoved {
  removed: string;
}

/** AnalysisBatch */
export interface AnalysisBatch {
  market: string;
  count: number;
  results: AnalysisResultRow[];
}

/** AnalysisBatchStatus */
export interface AnalysisBatchStatus {
  style: string;
  status: Record<string, boolean>;
}

/** AnalysisCompare */
export interface AnalysisCompare {
  stocks: AnalysisResultRow[];
}

/** AnalysisHealth */
export interface AnalysisHealth {
  analysis: string;
  llm: string;
  llmStatus: string;
  checkedAt: string;
  latencyMs: number;
  httpStatus: number;
  markets: string;
}

/** AnalysisLatest */
export interface AnalysisLatest {
  total: number;
  buys: number;
  holds: number;
  sells: number;
  results: DiagnosisHistoryRow[];
}

/** 一票一条的结论摘要（对比/批量共用）；error 非空表示该票诊断失败 */
export interface AnalysisResultRow {
  code: string;
  name?: string | null;
  decision?: string | null;
  confidence?: number | null;
  calibratedConfidence?: number | null;
  calibrationApplied?: boolean | null;
  position?: number | null;
  error?: string | null;
}

/** AnalystReport */
export interface AnalystReport {
  role: string;
  summary: string;
  sentiment: string;
  confidence: number;
}

/** ApprovalBatch */
export interface ApprovalBatch {
  approvalId: string;
  sessionId: string;
  assistantText: string;
  calls: ApprovalCall[];
  decisions: Record<string, boolean>;
  status: string;
  createdAt: number;
  expiresAt: number;
  allDecided: boolean;
}

/** ApprovalCall */
export interface ApprovalCall {
  callId: string;
  tool: string;
  args: Record<string, unknown>;
  decision: string;
}

/** ApprovalDecision */
export interface ApprovalDecision {
  sessionId: string;
  resumed: boolean;
  turnId?: string;
  text?: string;
  awaitingUser?: boolean;
  stop?: string;
  approval?: ApprovalBatch;
}

/** ApprovalDecisionBody */
export interface ApprovalDecisionBody {
  callId: string;
  granted: boolean;
}

/** ApprovalPending */
export interface ApprovalPending {
  sessionId: string;
  pending: boolean;
  approval?: ApprovalBatch;
}

/** BackfillPhase */
export interface BackfillPhase {
  status: string;
  completed: number;
  total: number;
  errors: string[];
}

/** BackfillProgress */
export interface BackfillProgress {
  status: string;
  startedAt?: string | null;
  completedAt?: string | null;
  phases: Record<string, BackfillPhase>;
  running?: boolean | null;
  floorDate?: string | null;
  windowDays?: number | null;
  windows?: BackfillWindow[];
  percent?: number | null;
}

/** BackfillStop */
export interface BackfillStop {
  status: string;
}

/** 单个 K 线回填窗口；skipped 是窗口内无历史（未上市/停牌），不是失败 */
export interface BackfillWindow {
  start: string;
  end: string;
  status: string;
  completed: number;
  total: number;
  skipped: number;
  failed: number;
  cursor?: string | null;
  errors: string[];
}

/** BacktestLogList */
export interface BacktestLogList {
  results: BacktestLogRow[];
}

/** log.jsonl 的一行（BacktestResultRepository 写入的运行摘要） */
export interface BacktestLogRow {
  runId: string;
  strategy: string;
  start: string;
  end: string;
  totalReturn: number;
  annReturn: number;
  sharpe: number;
  maxDrawdown: number;
  sortino: number;
  calmar: number;
  winRate: number;
  trades: number;
  periods: number;
  timestamp: string;
  realtimeSupplementedStocks: number;
  realtimeSupplementedDays: number;
}

/** BatchPick */
export interface BatchPick {
  code: string;
  name: string;
  industry: string;
  strategy: string;
  score: number;
  signal: string;
  reason: string;
  rank: number;
  techScore: number;
  fundamentalScore: number;
}

/** BatchRecommendations */
export interface BatchRecommendations {
  date: string;
  status: string;
  overall: BatchPick[];
  strategies: BatchStrategyPicks[];
}

/** BatchStatus */
export interface BatchStatus {
  date: string;
  status: string;
  totalScored: number;
  topCount: number;
  topScores: StockScore[];
  running: boolean;
}

/** BatchStatusBody */
export interface BatchStatusBody {
  codes: string[];
  style?: string;
}

/** BatchStrategyPicks */
export interface BatchStrategyPicks {
  strategy: string;
  picks: BatchPick[];
}

/** CacheStats */
export interface CacheStats {
  hits: number;
  misses: number;
  hitRate: number;
}

/** ChannelObserved */
export interface ChannelObserved {
  host: string;
  ratePerSecond: number;
  requests: number;
  status429: number;
  status403: number;
  errors: number;
  avgMillis: number;
}

/** ChannelPolicy */
export interface ChannelPolicy {
  channel: string;
  ratePerSecond: number;
  timeoutSeconds: number;
  maxAttempts: number;
  backoffMs: number;
}

/** ChannelsReport */
export interface ChannelsReport {
  policies: Record<string, ChannelPolicy>;
  observed: ChannelObserved[];
  blocked: boolean;
}

/** ChatAccepted */
export interface ChatAccepted {
  accepted: boolean;
  sessionId: string;
  queued: boolean;
  retryable: boolean;
  queuePosition?: string;
  eventsPath: string;
}

/** ChatBusy */
export interface ChatBusy {
  error: string;
  reason: string;
  retryable: boolean;
}

/** ChatHistory */
export interface ChatHistory {
  userId: string;
  sessions: ChatHistorySession[];
}

/** ChatHistoryMessage */
export interface ChatHistoryMessage {
  role: string;
  content: string;
  at: string;
  citations?: Citation[];
  stop?: string;
  kind?: string;
  turnId?: string;
  usable?: boolean;
}

/** ChatHistorySession */
export interface ChatHistorySession {
  sessionId: string;
  updatedAt: string;
  messageCount: number;
  rawMessageCount: number;
  turnState: string;
  visible: boolean;
  messages: ChatHistoryMessage[];
  rewoundThroughTurnId?: string;
  rewoundAt?: string;
  hiddenTurns?: number;
  hiddenMessageCount?: number;
  rewind?: RewindInfo;
}

/** ChatRejected */
export interface ChatRejected {
  accepted: boolean;
  reason: string;
  sessionId: string;
  retryable: boolean;
}

/** ChatReply */
export interface ChatReply {
  type: string;
  sessionId: string;
  turnId: string;
  text: string;
  awaitingUser: boolean;
  aborted: boolean;
  stop: string;
  incomplete: boolean;
  citations: Citation[];
}

/** ChatRequest */
export interface ChatRequest {
  message: string;
  sessionId?: string;
  hitl?: boolean;
}

/** Citation */
export interface Citation {
  id: string;
  url: string;
  title: string;
  siteName: string;
  publishedAt: string;
  summary: string;
  startIndex: number;
  endIndex: number;
}

/** CommandAudit */
export interface CommandAudit {
  account: string;
  total: number;
  limit: number;
  offset: number;
  count: number;
  hasMore: boolean;
  nextOffset: number;
  audit: CommandAuditRow[];
}

/** CommandAuditRow */
export interface CommandAuditRow {
  id: string;
  command: string;
  origin: string;
  idempotencyKey?: string | null;
  status: string;
  message: string;
  detail?: string | null;
  data: Record<string, unknown>;
  createdAt?: string | null;
}

/** 命令声明：parametersSchema 是给调用方的 JSON Schema，data 不属于声明 */
export interface CommandDescriptor {
  id: string;
  label: string;
  description: string;
  whenToUse?: string;
  parametersSchema: Record<string, unknown>;
  sensitivity: "READ" | "NETWORK" | "WRITE";
  costTier: "FREE" | "CHEAP" | "HEAVY";
  idempotent: boolean;
  mayNeedApproval: boolean;
}

/** CommandList */
export interface CommandList {
  commands: CommandDescriptor[];
  count: number;
}

/** CommandNeedsApproval */
export interface CommandNeedsApproval {
  command: string;
  status: string;
  error: string;
  sensitivity: string;
}

/** 执行结果；status 是 ToolStatus 名，NEEDS_APPROVAL/DENIED 表示没有执行 */
export interface CommandResult {
  command: string;
  origin: string;
  status: "OK" | "PARTIAL" | "FAILED" | "NEEDS_APPROVAL" | "DENIED";
  message: string;
  data: Record<string, unknown>;
  detail?: string | null;
}

/** 按分支填字段：单只(code)/全市场(all)/财报(fundamentals)/指数(index)/自选(默认) */
export interface DataCollectResult {
  collected?: number | null;
  code?: string | null;
  scope?: string | null;
  watchlist?: number | null;
  sectors?: number | null;
  codes?: number | null;
  async?: boolean | null;
  note?: string | null;
}

/** DataFeedAdapter */
export interface DataFeedAdapter {
  enabled?: boolean | null;
  topics: string[];
  markets: string[];
  failures: number;
  lastFailure?: string | null;
}

/** markets + 每个数据主题的可用性 + 每个适配器的注册情况（同一形状，不再按 detail 分叉） */
export interface DataFeedInfo {
  markets: string[];
  adapterCount: number;
  topics: Record<string, DataFeedTopic>;
  adapters: Record<string, DataFeedAdapter>;
}

/** DataFeedTopic */
export interface DataFeedTopic {
  registered?: boolean | null;
  available?: boolean | null;
  error?: string | null;
}

/** DataFreshness */
export interface DataFreshness {
  code: string;
  fresh: boolean;
  latestKLine: string;
  today: string;
}

/** 运行时台账条目：静态描述 + 健康度；误差字段是脱敏摘要，时间字段是 ISO-8601 */
export interface DataSourceInfo {
  id: string;
  provider: string;
  mode: string;
  asOf: string;
  costTier: string;
  topics: string[];
  markets: string[];
  writeBackMarkets: string[];
  registrationOrder: number;
  available: boolean;
  circuitOpen: boolean;
  routingEnabled: boolean;
  consecutiveFailures: number;
  successCount: number;
  failureCount: number;
  lastSuccess?: string | null;
  lastFailure?: string | null;
  lastLatencyMs?: number | null;
  briefError: string;
  authEnv?: string | null;
  notes: string;
}

/** profiles 是可用路由策略；sources 按注册顺序排列（registrationOrder 从 0 起） */
export interface DataSourceLedger {
  profiles: string[];
  sources: DataSourceInfo[];
}

/** DataStats */
export interface DataStats {
  code: string;
  bars: number;
  indexPath: boolean;
  gapTolerance: number;
  gapDays: number;
  gaps: string[];
  storePath: string;
}

/** DebateReport */
export interface DebateReport {
  rounds: number;
  avgBullBearSim: number;
  avgRoundDriftSim: number;
  debate: SimDrift;
  risk: SimDrift;
  detail: DebateRow[];
  note: string[];
}

/** DebateRow */
export interface DebateRow {
  code: string;
  round: number;
  bullBearSim: number;
  roundDriftSim: number;
  kind: string;
}

/** DiagnosisHistory */
export interface DiagnosisHistory {
  code: string;
  style: string;
  total: number;
  history: DiagnosisHistoryRow[];
}

/** DiagnosisHistoryRow */
export interface DiagnosisHistoryRow {
  code: string;
  name: string;
  date: string;
  decision: string;
  confidence?: number | null;
  calibratedConfidence?: number | null;
  calibrationApplied?: boolean;
  calibrationSamples?: number | null;
  position?: number | null;
  reasoning?: string | null;
  investStyle?: string;
  timestamp?: string;
}

/** DiagnosisTrend */
export interface DiagnosisTrend {
  code: string;
  decision: string;
  confidence: number;
  calibratedConfidence: number;
  calibrationApplied: boolean;
  calibrationSamples: number;
  position: number;
  trend: string;
  hasPrevious: boolean;
}

/** DiagnosisView */
export interface DiagnosisView {
  ticker: string;
  tickerName: string;
  date: string;
  decision: string;
  confidence: number;
  calibratedConfidence: number;
  calibrationApplied: boolean;
  calibrationSamples: number;
  reasoning: string;
  analystReports: AnalystReport[];
  debateSummary: string;
  investmentPlan: string;
  tradingPlan: string;
  riskDebateSummary: string;
  position: number;
  risk: string;
  exitPlan: string;
  stockholdersPlan: string;
  stockInfo?: StockInfoView | null;
  invalidation: string;
  degraded: boolean;
  degradedReason: string;
}

/** 统一错误体（框架 ErrorMapper 输出） */
export interface ErrorBody {
  error: string;
  code: string;
  details?: Record<string, unknown>;
}

/** ErrorText */
export interface ErrorText {
  error: string;
  code?: string;
}

/** FactorItem */
export interface FactorItem {
  factor: string;
  category: string;
  weight: number;
  intensity?: number | null;
  direction: string;
}

/** FactorList */
export interface FactorList {
  count: number;
  items: FactorItem[];
}

/** FreshnessSummary */
export interface FreshnessSummary {
  sessions: number;
  healthy: number;
  warning: number;
  critical: number;
  staleEvidence: number;
  staleRealtime: number;
  alerts: number;
  lastAlertAt?: number | null;
}

/** 总健康：键名保留 kline_store/news_cn 的历史下划线形状 */
export interface HealthAll {
  server: string;
  kline_store: string;
  news_cn: string;
}

/** HostAuth */
export interface HostAuth {
  mode: string;
  login?: string;
  refresh?: string;
  logout?: string;
  me?: string;
}

/** HostLimits */
export interface HostLimits {
  maxDiagnosisCodes: number;
}

/** 客户端 Host Profile：local/cloud 的 API 基址、鉴权、SSE 与能力集 */
export interface HostProfile {
  schemaVersion: number;
  host: string;
  apiBase: string;
  auth: HostAuth;
  sse: HostSse;
  capabilities: string[];
  limits: HostLimits;
  server: HostServer;
}

/** HostServer */
export interface HostServer {
  version: string;
}

/** HostSse */
export interface HostSse {
  events: string;
  auth: string;
}

/** HottestSector */
export interface HottestSector {
  name: string;
  heat: number;
  appearanceDays: number;
  avgChangePct: number;
}

/** 指标行：date 恒有，其余按指标而定（macd / rsi / kdj / boll / ma） */
export interface IndicatorRow {
  date: string;
  dif?: number;
  dea?: number;
  macdHist?: number;
  rsi?: number;
  k?: number;
  d?: number;
  j?: number;
  upper?: number;
  middle?: number;
  lower?: number;
  bandwidth?: number;
  ma5?: number;
  ma10?: number;
  ma20?: number;
  ma60?: number;
}

/** 指标响应；未知指标时 indicator=null、data=[]、error 为原因（仍是 200） */
export interface IndicatorSeries {
  indicator?: string | null;
  data: IndicatorRow[];
  error?: string | null;
}

/** InvalidationReport */
export interface InvalidationReport {
  conditions: number;
  byKind: KindCount[];
  automatable: number;
  automatableRatio: number;
  sampleSufficient: boolean;
  note: string[];
}

/** InvestorProfile */
export interface InvestorProfile {
  userId: string;
  riskTolerance: "CONSERVATIVE" | "BALANCED" | "AGGRESSIVE";
  horizon: "SHORT_TERM" | "MEDIUM_TERM" | "LONG_TERM";
  style: "VALUE" | "GROWTH" | "TREND";
  totalCapital: number;
  maxSinglePosition: number;
  createdAt: string;
  updatedAt: string;
}

/** KindCount */
export interface KindCount {
  kind: string;
  n: number;
  automatable: boolean;
}

/** KlineBar */
export interface KlineBar {
  date: string;
  open: number;
  high: number;
  low: number;
  close: number;
  volume: number;
  amount: number;
}

/** Latency */
export interface Latency {
  count: number;
  avgMs: number;
  minMs: number;
  maxMs: number;
}

/** 回填：skippedNotMature（没到期，正常）与 skippedNoData（拿不到行情，故障）分开计数 */
export interface LedgerBackfillResult {
  account: string;
  today: string;
  scanned: number;
  filled: number;
  skippedNotMature: number;
  skippedNoData: number;
}

/** LedgerBucket */
export interface LedgerBucket {
  key: string;
  samples: number;
  directionHitRate: number;
  excessHitRate: number;
  avgRet: number;
  avgExcess: number;
  avgMae: number;
  worstMae: number;
  avgConfidence?: number | null;
  sufficient: boolean;
}

/** LedgerCalibration */
export interface LedgerCalibration {
  band: string;
  samples: number;
  claimedAvgPercent: number;
  actualHitRate: number;
  sufficient: boolean;
}

/** LedgerImportResult */
export interface LedgerImportResult {
  account: string;
  dir: string;
  scanned: number;
  imported: number;
  skipped: number;
}

/** LedgerPending */
export interface LedgerPending {
  account: string;
  today: string;
  count: number;
  pending: LedgerPendingRow[];
}

/** LedgerPendingRow */
export interface LedgerPendingRow {
  diagnosisId: string;
  asOf: string;
  market: string;
  ticker: string;
  strategy: string;
  decision: string;
  position: number;
  confidence?: number | null;
  horizonDays: number;
  dueDate: string;
  daysUntilDue: number;
  maturity: string;
  quality: string;
  coverage?: number | null;
}

/** LedgerRoleRow */
export interface LedgerRoleRow {
  role: string;
  stance: string;
  kind: string;
  samples: number;
  hits: number;
  hitRate: number;
  avgRet: number;
  sufficient: boolean;
}

/** LedgerRoles */
export interface LedgerRoles {
  account: string;
  slice: string;
  roles: LedgerRoleRow[];
  notes: string[];
}

/** LedgerStats */
export interface LedgerStats {
  totalRows: number;
  excludedRows: number;
  qualityCounts: Record<string, number>;
  unknownConfidenceRows: number;
  directionalTotal: number;
  byStrategy: LedgerBucket[];
  byHorizon: LedgerBucket[];
  calibration: LedgerCalibration[];
  notes: string[];
  account: string;
  source: string;
}

/** LlmReport */
export interface LlmReport {
  requests: number;
  promptTokens: number;
  completionTokens: number;
  cacheCreationTokens: number;
  cacheHitTokens: number;
  cacheMissTokens: number;
  serverToolCalls: number;
  cacheHitRate: number;
  firstTokenSamples: number;
  avgFirstTokenMs: number;
  maxFirstTokenMs: number;
  byModel: Record<string, number>;
  byRole: Record<string, RoleUsage>;
  note: string[];
}

/** 自选概览行；error 非空时行情与判断字段为 null（单只失败不拖垮整页） */
export interface MarketOverviewRow {
  code: string;
  name?: string | null;
  price?: number | null;
  changePct?: number | null;
  pe?: number | null;
  peTtm?: number | null;
  lastDecision?: string | null;
  lastDate?: string | null;
  error?: string | null;
}

/** 行情：缺失字段为 null（源相关），停牌/无成交时 volume 也是 null；volume=手、amount=万元（全仓统一口径） */
export interface MarketQuote {
  code: string;
  name: string;
  market: string;
  curPrice?: number | null;
  lastClose?: number | null;
  open?: number | null;
  high?: number | null;
  low?: number | null;
  volume?: number | null;
  amount?: number | null;
  pe?: number | null;
  peTtm?: number | null;
  pb?: number | null;
  marketCap?: number | null;
  eps?: number | null;
  high52w?: number | null;
  low52w?: number | null;
  changePct?: number | null;
  source?: string | null;
}

/** 单条记忆：比列表条目多 position（当时建议仓位）与 reasoning（当时推理） */
export interface MemoryDetail {
  ticker: string;
  investStyle: string;
  market: string;
  date: string;
  decision: string;
  confidence: number;
  position: number;
  reasoning: string;
  pending: boolean;
  rawReturn: string;
  alphaReturn: string;
  holdingDays: string;
  reflection: string;
}

/** MemoryEntry */
export interface MemoryEntry {
  ticker: string;
  investStyle: string;
  market: string;
  date: string;
  decision: string;
  confidence: number;
  pending: boolean;
  rawReturn: string;
  alphaReturn: string;
  holdingDays: string;
  reflection: string;
}

/** MemoryList */
export interface MemoryList {
  count: number;
  entries: MemoryEntry[];
}

/** 复盘结果：reflected=false 表示早已复盘过、本次没有跑模型；两种结局都带当前条目 */
export interface MemoryReflect {
  message: string;
  reflected: boolean;
  entry: MemoryDetail;
}

/** MessageBody */
export interface MessageBody {
  message: string;
}

/** MonitorStats */
export interface MonitorStats {
  memoryEntries: number;
  markets: string;
}

/** PlaybookActivate */
export interface PlaybookActivate {
  id: string;
  activated: boolean;
  note: string;
}

/** 一条心法；avgRet/holdoutSamples/holdoutHitRate 为 null 表示没有这个数（不是 0） */
export interface PlaybookEntry {
  id: string;
  role: string;
  slice: string;
  stance: string;
  status: string;
  version: number;
  finding: string;
  rule: string;
  samples: number;
  hits: number;
  avgRet?: number | null;
  holdoutSamples?: number | null;
  holdoutHitRate?: number | null;
  verifyNote: string;
}

/** PlaybookGenerate */
export interface PlaybookGenerate {
  account: string;
  scanned: number;
  created: number;
  skipped: number;
}

/** PlaybookList */
export interface PlaybookList {
  account: string;
  entries: PlaybookEntry[];
  notes: string[];
}

/** PlaybookRetire */
export interface PlaybookRetire {
  id: string;
  retired: boolean;
}

/** 时间外检验；pass=false 时 holdout 两项为 null（样本不够，没有命中率可言） */
export interface PlaybookVerify {
  id: string;
  pass: boolean;
  note: string;
  holdoutSamples?: number | null;
  holdoutHitRate?: number | null;
}

/** PmBucket */
export interface PmBucket {
  range: string;
  samples: number;
  hits: number;
  hitRate: number;
}

/** PmCalibration */
export interface PmCalibration {
  applicable: boolean;
  samples: number;
  verdict: string;
  reliability: PmBucket[];
}

/** PmDossier */
export interface PmDossier {
  account: string;
  source: string;
  profile: PmProfile;
  timeline: PmTimelineRow[];
  calibration: PmCalibration;
  calibrationOutOfSample: PmSelectionComparison;
  calibrationEffect: PmSelectionComparison;
  summary: PmSummary;
  notes: string[];
}

/** PmProfile */
export interface PmProfile {
  id: string;
  label: string;
  patron: string;
  coreBelief: string;
  decisionFrame: string;
  adviceStyle: string;
  risk: PmRisk;
  horizon: string;
}

/** PmRisk */
export interface PmRisk {
  maxPositionPct: number;
  maxDrawdownPct: number;
  stopLossTolerancePct: number;
}

/** PmSelectionComparison */
export interface PmSelectionComparison {
  threshold: number;
  rawSelected: number;
  rawHitRate: number | null;
  calibratedSelected: number;
  calibratedHitRate: number | null;
  verdict: string;
}

/** PmSummary */
export interface PmSummary {
  total: number;
  backfilled: number;
  excluded: number;
  qualityCounts: Record<string, number>;
  unknownConfidence: number;
  byAction: Record<string, number>;
  avgReturn: number | null;
  hitRate: number | null;
  verdict: string;
}

/** confidence 是当时的事实；calibratedConfidence 是读取时的视图（无自评置信度时为 null） */
export interface PmTimelineRow {
  asOf: string | null;
  ticker: string;
  market: string;
  decision: string;
  position: number;
  confidence: number | null;
  calibratedConfidence: number | null;
  strategy: string;
  quality: string;
  coverage?: number | null;
  horizonDays?: number | null;
  retAtHorizon?: number | null;
  excessAtHorizon?: number | null;
  mae?: number | null;
  backfilled: boolean;
}

/** PortfolioExecute */
export interface PortfolioExecute {
  trade: string;
  cash: string;
}

/** PortfolioHolding */
export interface PortfolioHolding {
  code: string;
  name: string;
  shares: number;
  costBasis: string;
}

/** 组合状态；金额是展示口径字符串（两位小数/带正号），不是再计算用数值 */
export interface PortfolioState {
  cash: string;
  holdings: PortfolioHolding[];
  trades: number;
  pnl: string;
  pnlPct: string;
}

/** PrecomputeReadiness */
export interface PrecomputeReadiness {
  ready: boolean;
  issues: string[];
  readyFactors: Record<string, boolean>;
  skippedFactors: Record<string, boolean>;
}

/** PrecomputeStatus */
export interface PrecomputeStatus {
  earliestDate: string;
  latestDate: string;
  tradingDays: number;
  totalFactorRows: number;
  running: boolean;
  phase: string;
  totalStocks: number;
  doneStocks: number;
  progressPct: number;
}

/** PrecomputeTechStatus */
export interface PrecomputeTechStatus {
  running: boolean;
  progressPct: number;
  totalStocks: number;
  doneStocks: number;
}

/** 缺省字段用默认值；传了非法枚举值一律 400 */
export interface ProfileUpdateBody {
  userId?: string;
  riskTolerance?: "CONSERVATIVE" | "BALANCED" | "AGGRESSIVE";
  horizon?: "SHORT_TERM" | "MEDIUM_TERM" | "LONG_TERM";
  style?: "VALUE" | "GROWTH" | "TREND";
  totalCapital?: number;
  maxSinglePosition?: number;
}

/** Pulse */
export interface Pulse {
  code: string;
  market: string;
  quote?: string | null;
  lastDiagnosis?: DiagnosisHistoryRow | null;
}

/** QuantBacktestCancel */
export interface QuantBacktestCancel {
  runId: string;
  cancelled: boolean;
  state: string;
  message: string;
}

/** QuantBacktestProgress */
export interface QuantBacktestProgress {
  running: boolean;
  state?: string;
  strategyId?: string;
  currentDay?: number;
  totalDays?: number;
  date?: string;
  error?: string;
}

/** QuantBacktestSubmit */
export interface QuantBacktestSubmit {
  status: string;
  strategy: string;
  runId: string;
  totalDays: number;
}

/** QuantBatchScores */
export interface QuantBatchScores {
  date: string;
  count: number;
  strategy: string;
  aiguGate: number;
  aiguWeakZone: boolean;
  scores: ScoredStock[];
}

/** Question */
export interface Question {
  questionId: string;
  sessionId: string;
  turnId?: string;
  text: string;
  options: string[];
  status: string;
  answer?: string;
  createdAt: number;
  answeredAt?: number;
}

/** QuestionAnswer */
export interface QuestionAnswer {
  sessionId: string;
  question: Question;
  continued: boolean;
  continuationError?: string;
  continuationQueued?: string;
}

/** QuestionAnswerBody */
export interface QuestionAnswerBody {
  answer: string;
  continue?: boolean;
}

/** QuestionList */
export interface QuestionList {
  sessionId: string;
  questions: Question[];
}

/** QuestionWithdraw */
export interface QuestionWithdraw {
  sessionId: string;
  question: Question;
}

/** ReadinessCoverage */
export interface ReadinessCoverage {
  kline: number;
  klineEnough120: number;
  fundamentals: number;
  news: number;
  fundFlow: number;
}

/** ReadinessGaps */
export interface ReadinessGaps {
  noKline: string[];
  insufficientBars: string[];
  noFundamentals: string[];
  noNews: string[];
  noFundFlow: string[];
  gapCounts: Record<string, number>;
}

/** ReadinessReport */
export interface ReadinessReport {
  checkDate: string;
  summary: ReadinessSummary;
  gaps: ReadinessGaps;
}

/** ReadinessSummary */
export interface ReadinessSummary {
  totalStocks: number;
  klineHasData: number;
  klineEnough120: number;
  klineEnough20: number;
  klineFresh: number;
  fundHasData: number;
  fundEnoughYoy: number;
  fundEnoughStability: number;
  newsHasData: number;
  newsFresh: number;
  flowHasData: number;
  flowFresh: number;
  sectorHeatReady: number;
  allFiveReady: number;
  allFiveFresh: number;
  sectorSnapshots: Record<string, number>;
  coverage?: ReadinessCoverage | null;
}

/** RepairList */
export interface RepairList {
  account: string;
  total: number;
  limit: number;
  offset: number;
  codes: string[];
  count: number;
  repairs: RepairRow[];
}

/** RepairRow */
export interface RepairRow {
  runId: string;
  at: string;
  code: string;
  key?: string | null;
  detail?: string | null;
  remainingIssues: number;
}

/** ReplayCsv */
export interface ReplayCsv {
  csv: string;
  count: number;
}

/** ReplayDay */
export interface ReplayDay {
  date: string;
  decision: string;
  confidence: number;
  position: number;
  entryPrice?: number;
  exitPrice?: number;
  returnPct?: number;
  win: boolean;
}

/** ReplayResult */
export interface ReplayResult {
  runId: string;
  market: string;
  from: string;
  to: string;
  stocks: StockReplay[];
  totalRuns: number;
  wins: number;
  losses: number;
  winRate: number;
  avgReturn: number;
  elapsedMs: number;
}

/** ReplayRun */
export interface ReplayRun {
  runId: string;
  kind: string;
  title: string;
  status: string;
  terminal: boolean;
  currentStep?: string | null;
  stepsDone: number;
  elapsedMs: number;
  summary?: string | null;
  error?: string | null;
  resultAvailable: boolean;
  result?: ReplayResult;
}

/** ReplaySubmit */
export interface ReplaySubmit {
  runId: string;
  kind: string;
  status: string;
  market: string;
  from: string;
  to: string;
  stocks: number;
  estimatedDiagnoses: number;
  estimatedLlmCalls: number;
  budgetDiagnoses: number;
  statusUrl: string;
  resultUrl: string;
  cancelUrl: string;
  note: string;
}

/** ReportDetail */
export interface ReportDetail {
  reportId: string;
  title: string;
  indexed: boolean;
  createdAt: string;
  markdown: string;
  sources: string[];
  cards: ReportSourceCard[];
}

/** ReportList */
export interface ReportList {
  account: string;
  reports: ReportSummary[];
}

/** ReportSourceCard */
export interface ReportSourceCard {
  id: string;
  title: string;
  url: string;
  siteName: string;
  publishedAt: string;
  summary: string;
}

/** ReportSummary */
export interface ReportSummary {
  reportId: string;
  title: string;
  indexed: boolean;
  createdAt: string;
}

/** RerunResult */
export interface RerunResult {
  rerun: string;
  decision: string;
  confidence: number;
  calibratedConfidence: number;
  calibrationApplied: boolean;
  calibrationSamples: number;
  position: number;
}

/** RewindBody */
export interface RewindBody {
  throughTurnId: string;
  reason?: string;
}

/** RewindInfo */
export interface RewindInfo {
  throughTurnId: string;
  cutSeq: number;
  hiddenTurns: number;
  hiddenMessageCount: number;
  at: string;
}

/** RewindResult */
export interface RewindResult {
  rewound: boolean;
  sessionId: string;
  throughTurnId: string;
  cutSeq: number;
  hiddenTurns: number;
  note: string;
}

/** Role */
export interface Role {
  id: string;
  label: string;
  responsibility: string;
  identity: string;
  markets: string[];
  agentAccess: string;
  kind: string;
}

/** RoleList */
export interface RoleList {
  roles: Role[];
  count: number;
}

/** RoleUsage */
export interface RoleUsage {
  requests: number;
  promptTokens: number;
  cacheHitRate: number;
  avgFirstTokenMs: number;
}

/** RunCancel */
export interface RunCancel {
  runId: string;
  status: string;
  cancelled: boolean;
  message: string;
}

/** RunView */
export interface RunView {
  runId: string;
  kind: string;
  title: string;
  status: string;
  terminal: boolean;
  executed: boolean;
  currentStep?: string | null;
  stepsDone: number;
  elapsedMs: number;
  summary?: string | null;
  error?: string | null;
}

/** ScheduleCancelled */
export interface ScheduleCancelled {
  cancelled: boolean;
}

/** ScheduleCreated */
export interface ScheduleCreated {
  result: string;
}

/** ScheduleItem */
export interface ScheduleItem {
  id: string;
  name: string;
  cron: string;
  paused: boolean;
  prompt: string;
  nextFireAt: string | null;
  lastFiredAt: string | null;
  lastStatus: string | null;
  lastError: string | null;
  failureCount: number;
  autoDisabled: boolean;
}

/** ScheduleList */
export interface ScheduleList {
  schedules: ScheduleItem[];
}

/** SchedulePaused */
export interface SchedulePaused {
  paused: boolean;
}

/** ScheduleResumed */
export interface ScheduleResumed {
  resumed: boolean;
}

/** ScheduleRunItem */
export interface ScheduleRunItem {
  id: string;
  ok: boolean;
  firedAt: string;
  result: string;
  error: string;
}

/** ScheduleRuns */
export interface ScheduleRuns {
  scheduleId: string;
  runs: ScheduleRunItem[];
}

/** ScheduleStarted */
export interface ScheduleStarted {
  scheduleId: string;
  started: boolean;
  runId?: string | null;
  message: string;
}

/** SchedulerRecentRun */
export interface SchedulerRecentRun {
  job: string;
  runId: string;
  owner: string;
  startedAt: string;
  finishedAt?: string | null;
  status: string;
  error?: string | null;
}

/** 三种结局：started（带 runId/note）/ skipped（带 reason）/ 未知任务（带 error） */
export interface SchedulerRunNow {
  status?: string | null;
  runId?: string | null;
  note?: string | null;
  reason?: string | null;
  error?: string | null;
}

/** SchedulerStatus */
export interface SchedulerStatus {
  running: boolean;
  mode: string;
  leader: boolean;
  owner: string | null;
  leaseExpiresAt: string | null;
  accepting: boolean;
  recentRuns: SchedulerRecentRun[];
  runsError?: string | null;
  tasks: SchedulerTask[];
}

/** SchedulerTask */
export interface SchedulerTask {
  id: string;
  cron: string;
  nextRun: string;
  lastRan?: string | null;
  lastDurationMs?: number | null;
  lastOk?: boolean | null;
}

/** 评分 + 艾古规则决策；aiguRule 为规则优先选股结果，批量评分接口为 null */
export interface ScoredStock {
  code: string;
  name: string;
  industry: string;
  techScore: number;
  fundamentalScore: number;
  sentimentScore: number;
  flowScore: number;
  valueScore: number;
  momentumScore: number;
  garpScore: number;
  aiguScore: number;
  valuationScore: number;
  roadmapStage: number;
  bearStrike: number;
  counterStrike: number;
  consolZone: number;
  aiguBase: number;
  aiguBear: number;
  aiguStrike: number;
  aiguPullback: number;
  aiguPattern: boolean;
  aiguFail: string[];
  aiguRule?: AiguRuleView | null;
}

/** ScreenSignal */
export interface ScreenSignal {
  code: string;
  screenerName: string;
  score: number;
  reason: string;
  signalDate?: string | null;
}

/** SearchHit */
export interface SearchHit {
  code: string;
  name: string;
  market: string;
  exchange?: string | null;
  board?: string | null;
  area?: string | null;
}

/** SearchResponse */
export interface SearchResponse {
  query: string;
  count: number;
  results: SearchHit[];
}

/** SectorAcceleration */
export interface SectorAcceleration {
  source: string;
  requestedSource: string;
  type: string;
  days: number;
  asOf?: string | null;
  stale: boolean;
  staleDays?: number | null;
  entries: AccelEntry[];
}

/** SectorDay */
export interface SectorDay {
  date: string;
  sectors: SectorEntry[];
}

/** SectorEntry */
export interface SectorEntry {
  name: string;
  changePct: number;
  stockCount: number;
  leader: string;
}

/** staleDays 为 null 表示从未采集（不是 0 天） */
export interface SectorTrend {
  source: string;
  requestedSource: string;
  type: string;
  asOf?: string | null;
  stale: boolean;
  staleDays?: number | null;
  days: SectorDay[];
  hottest: HottestSector[];
}

/** Sentiment */
export interface Sentiment {
  market: string;
  total: number;
  bullish: number;
  bearish: number;
  neutral: number;
  temperature: string;
  bullRatio: string;
}

/** 归档回执；失败时 archived/alreadyArchived 等为 null，code 说明原因 */
export interface SessionArchived {
  success: boolean;
  archived?: boolean | null;
  alreadyArchived?: boolean | null;
  sessionId?: string | null;
  nextSessionId?: string | null;
  messageCount?: number | null;
  queued?: number | null;
  reason?: string | null;
  code?: string | null;
}

/** SessionContinued */
export interface SessionContinued {
  sessionId: string;
  resumed: boolean;
  queued: number;
}

/** SessionFreshness */
export interface SessionFreshness {
  sessionId: string;
  title: string;
  status: string;
  staleEvidence: number;
  staleRealtime: number;
  alerts: number;
  lastAlertAt?: number | null;
  lastAlertAgeMs?: number | null;
  staleEntries: StaleEntry[];
}

/** SessionInterrupted */
export interface SessionInterrupted {
  sessionId: string;
  requested: boolean;
  wasRunning: boolean;
  queuePaused: boolean;
}

/** SessionItem */
export interface SessionItem {
  id: string;
  updatedAt: string;
  eventCount: number;
  turnState: string;
  exists: boolean;
  visible: boolean;
  live: boolean;
  idleMs: number;
  awaitingMs: number;
  stalled: boolean;
  queued: number;
  queuePaused: boolean;
}

/** SessionList */
export interface SessionList {
  sessions: SessionItem[];
}

/** 永久删除回执（不可恢复） */
export interface SessionPurged {
  success: boolean;
  purged?: boolean | null;
  sessionId?: string | null;
  messageCount?: number | null;
  queued?: number | null;
  reason?: string | null;
  code?: string | null;
}

/** SessionRestored */
export interface SessionRestored {
  success: boolean;
  restored?: boolean | null;
  alreadyVisible?: boolean | null;
  sessionId?: string | null;
  reason?: string | null;
  code?: string | null;
}

/** SessionStatus */
export interface SessionStatus {
  sessionId: string;
  lastSeq: number;
  turnState: string;
  live: boolean;
  running: boolean;
  awaitingApproval: boolean;
  approvalId: string;
  awaitingQuestion: boolean;
  questionCount: number;
  queued: number;
  inflight: number;
  steerPending: number;
  queuePaused: boolean;
  queueFull: boolean;
  occupied: boolean;
  canAccept: boolean;
  admission: string;
}

/** mode：steered/queued/turn/unknown/rejected；rejected 用 retryable 区分改内容或稍后重试 */
export interface SessionSteered {
  sessionId: string;
  mode: "steered" | "queued" | "turn" | "unknown" | "rejected";
  steerId?: string | null;
  position?: number | null;
  reason?: string | null;
  retryable: boolean;
  error?: string | null;
}

/** 一个配置项的当前状态。secret=true 时只有 masked（前后各 4 位），value 为空；secret=false 时 value 是明文（模型/网关）。scope=global（共享配置，重启生效）或 account（当前账户覆盖，立即生效） */
export interface SettingKey {
  key: string;
  label: string;
  usage: string;
  requiredFor: string;
  hint: string;
  scope: string;
  secret: boolean;
  configured: boolean;
  source: string;
  value: string;
  masked: string;
  immediate: boolean;
}

/** SettingKeys */
export interface SettingKeys {
  configPath: string;
  accountId: string | null;
  cloud: boolean;
  restartRequired: boolean;
  fields: SettingKey[];
}

/** SettingKeysSaved */
export interface SettingKeysSaved {
  saved: boolean;
  restartRequired: boolean;
  configPath: string;
  accountId: string | null;
  scope: string;
  fields: SettingKey[];
}

/** scope 缺省 global；account 接受 3 个密钥 + LLM_BASE_URL / LLM_BACKUP_URL / LLM_FAST_MODEL / LLM_DEEP_MODEL。values 里的空串表示不改；删除必须显式放进 clear */
export interface SettingsKeysBody {
  scope?: string;
  values?: Record<string, string>;
  clear?: string[];
}

/** SetupBackfill */
export interface SetupBackfill {
  status: string;
  running: boolean;
  percent: number;
  currentWindow?: string | null;
  updatedAt?: string | null;
}

/** SetupCheck */
export interface SetupCheck {
  tier: string;
  model: string;
  ok: boolean;
  httpStatus: number;
  latencyMs: number;
  finishReason?: string | null;
  errorKind?: string | null;
  message: string;
}

/** SetupData */
export interface SetupData {
  backfill: SetupBackfill;
  quote: SetupQuote;
  stockIndexCodes: number;
}

/** SetupHealth */
export interface SetupHealth {
  status: string;
  latencyMs: number;
  detail: string;
}

/** configured 只等于当前生效 key 非空（与 LlmGateFilter 同源）；health/verified/attention 是建议性信息，不阻塞聊天 */
export interface SetupLlm {
  configured: boolean;
  keySource: string;
  baseUrl: string;
  backupConfigured: boolean;
  fastModel: string;
  deepModel: string;
  health: SetupHealth;
  verified: Record<string, boolean>;
  attention: string;
}

/** baseUrl 与当前生效网关不同时必须同时带 apiKey；空 key = 只测当前网关 */
export interface SetupLlmTestBody {
  baseUrl?: string;
  fastModel?: string;
  deepModel?: string;
  apiKey?: string;
}

/** SetupLlmTestResult */
export interface SetupLlmTestResult {
  ok: boolean;
  checks: SetupCheck[];
  message: string;
}

/** SetupQuote */
export interface SetupQuote {
  codes: number;
  latest?: string | null;
}

/** SetupStatus */
export interface SetupStatus {
  available: boolean;
  profile: string;
  accountId: string | null;
  llm: SetupLlm;
  data: SetupData;
  setupRequired: boolean;
  nextStep: string;
}

/** SimDrift */
export interface SimDrift {
  sim: number;
  drift: number;
}

/** SimpleStatus */
export interface SimpleStatus {
  status: string;
}

/** 站点配方；url 是带 {name} 占位的模板 */
export interface Site {
  id: string;
  title: string;
  url: string;
  params: string[];
  source: "builtin" | "user";
}

/** SiteDeleted */
export interface SiteDeleted {
  id: string;
  deleted: boolean;
}

/** SiteList */
export interface SiteList {
  sites: Site[];
}

/** SiteSaveBody */
export interface SiteSaveBody {
  url: string;
  title?: string;
  params?: string[];
}

/** SiteSaved */
export interface SiteSaved {
  id: string;
  saved: boolean;
}

/** 试抓结果；suspect 非空 = 内容像反爬页/JS 空壳，ok 才表示真的能抓 */
export interface SiteVerified {
  url: string;
  status: number;
  title?: string | null;
  chars: number;
  suspect?: string | null;
  ok: boolean;
  snippet: string;
}

/** 两种姿势：给 id（验证已保存的）或给 url 草稿模板 */
export interface SiteVerifyBody {
  id?: string;
  url?: string;
  params?: string[];
  values?: Record<string, string>;
}

/** StaleEntry */
export interface StaleEntry {
  evidenceId: string;
  tool: string;
  freshness: string;
  ttl: string;
  ageSeconds: number;
  state: string;
}

/** SteerBody */
export interface SteerBody {
  message: string;
  hitl?: boolean;
}

/** StockIdentityView */
export interface StockIdentityView {
  code: string;
  name: string;
  market: string;
}

/** 诊断附带的股票分类元数据（交易所/板块/地区/行业/概念） */
export interface StockInfoView {
  identity: StockIdentityView;
  exchange: string;
  board: string;
  area: string;
  industry: string;
  conceptTags: string[];
}

/** StockReplay */
export interface StockReplay {
  code: string;
  totalRuns: number;
  wins: number;
  losses: number;
  winRate: number;
  avgReturn: number;
  avgWinReturn: number;
  avgLossReturn: number;
  results: ReplayDay[];
}

/** StockScore */
export interface StockScore {
  code: string;
  name: string;
  industry: string;
  techScore: number;
  fundamentalScore: number;
  sentimentScore: number;
  flowScore: number;
  valueScore: number;
  momentumScore: number;
  garpScore: number;
  aiguScore: number;
  valuationScore: number;
  roadmapStage: number;
  bearStrike: number;
  counterStrike: number;
  consolZone: number;
  aiguBase: number;
  aiguBear: number;
  aiguStrike: number;
  aiguPullback: number;
}

/** ok=false 即被禁用；ok=true 仍可能有 warning */
export interface StrategyCheck {
  ok: boolean;
  status: string;
  warnings: string[];
  errors: string[];
}

/** StrategyHealth */
export interface StrategyHealth {
  mode: string;
  disabled: string[];
  strategies: Record<string, StrategyCheck>;
}

/** factors 与 factorGroups 互斥：带 strategy 时给该策略有权重的因子，否则给核心因子分组摘要 */
export interface StrategyScore {
  code: string;
  name: string;
  industry: string;
  scores: StrategyScores;
  strategy?: string | null;
  strategyLabel?: string | null;
  factors?: FactorList | null;
  factorGroups?: Record<string, number[]> | null;
  roadmapStage: number;
}

/** StrategyScores */
export interface StrategyScores {
  aigu: number;
  value: number;
  momentum: number;
  garp: number;
}

/** SuccessBody */
export interface SuccessBody {
  success: boolean;
}

/** SystemReport */
export interface SystemReport {
  uptime: string;
  startTime: string;
  cache: {
  hitRate: number;
  totalHits: number;
  totalMisses: number;
  byType: Record<string, CacheStats>;
};
  adapters: Record<string, Latency>;
  diagnosis: {
  total: number;
  success: number;
  failed: number;
  successRate: number;
  lastDurationMs: number;
};
  llm: {
  tokensUsed: number;
  estimatedCost: string;
};
  dataCollection?: {
  lastTime: string;
  stockCount: number;
  durationMs: number;
} | null;
}

/** TaskProgress */
export interface TaskProgress {
  task: string;
  running: boolean;
  phase?: string | null;
  completedSteps: number;
  elapsedSeconds: number;
  startedAt: string | null;
  lastOk: boolean;
  lastDurationMs: number;
  lastError: string | null;
  describe: string;
}

/** TaskProgressAll */
export interface TaskProgressAll {
  tasks: Record<string, TaskProgress>;
}

/** ToolFreshnessReport */
export interface ToolFreshnessReport {
  checkedAt: string;
  accountId: string;
  summary: FreshnessSummary;
  sessions: SessionFreshness[];
}

/** ToolGrant */
export interface ToolGrant {
  sessionId: string;
  tool: string;
  granted: boolean;
  grantedTools: string[];
}

/** ToolGrantBody */
export interface ToolGrantBody {
  tool: string;
  granted: boolean;
}

/** 盯盘：events/reviews 是会话事件原始载荷，数量已截断（20 / 5） */
export interface Watch {
  sessionId: string;
  pending: number;
  running: boolean;
  reviewsToday: number;
  maxReviewsPerDay: number;
  lastReviewAt: string;
  events: WatchEvent[];
  reviews: WatchReview[];
}

/** WatchEvent */
export interface WatchEvent {
  eventId: string;
  kind: string;
  code: string;
  name: string;
  market: string;
  source: string;
  observedAt: string;
  summary: string;
  facts: Record<string, unknown>;
}

/** WatchReview */
export interface WatchReview {
  eventIds: string[];
  ok: boolean;
  text: string;
  error?: string | null;
  turnId?: string | null;
  startedAt: number;
  finishedAt: number;
  reviewedAt: string;
}

/** Watchlist */
export interface Watchlist {
  market: string;
  stocks: string[];
}

/** WatchlistOverview */
export interface WatchlistOverview {
  market: string;
  count: number;
  stocks: MarketOverviewRow[];
}

/** WatchlistSaved */
export interface WatchlistSaved {
  saved: number;
}
