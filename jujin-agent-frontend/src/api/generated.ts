// 由 scripts/gen-api-types.mjs 从 docs/openapi.json 生成，请勿手改。
// 修改契约请改 ApiContracts.java，再 npm run gen:api。

/** Alert */
export interface Alert {
  code: string;
  name: string;
  targetPrice: number;
  direction: string;
  triggered: boolean;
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
  decisions: Record<string, unknown>;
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

/** ApprovalPending */
export interface ApprovalPending {
  sessionId: string;
  pending: boolean;
  approval?: ApprovalBatch;
}

/** BackfillProgress */
export interface BackfillProgress {
  status: string;
  startedAt?: string | null;
  completedAt?: string | null;
  phases: Record<string, unknown>;
  running?: boolean | null;
}

/** BackfillStop */
export interface BackfillStop {
  status: string;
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

/** BatchStrategyPicks */
export interface BatchStrategyPicks {
  strategy: string;
  picks: BatchPick[];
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

/** ChannelsReport */
export interface ChannelsReport {
  policies: Record<string, unknown>;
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

/** DataFreshness */
export interface DataFreshness {
  code: string;
  fresh: boolean;
  latestKLine: string;
  today: string;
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
  stockInfo?: Record<string, unknown>;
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
  qualityCounts: Record<string, unknown>;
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
  byModel: Record<string, unknown>;
  byRole: Record<string, unknown>;
  note: string[];
}

/** MarketQuote */
export interface MarketQuote {
  code: string;
  name: string;
  market: string;
  curPrice?: number;
  lastClose?: number;
  open?: number;
  high?: number;
  low?: number;
  volume?: number;
  amount?: number;
  pe?: number;
  peTtm?: number;
  pb?: number;
  marketCap?: number;
  eps?: number;
  high52w?: number;
  low52w?: number;
  changePct?: number;
  source?: string;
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

/** ObjectList */
export interface ObjectList {
  results: Record<string, unknown>[];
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
  gapCounts: Record<string, unknown>;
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
  sectorSnapshots: Record<string, unknown>;
  coverage?: ReadinessCoverage | null;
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

/** SimDrift */
export interface SimDrift {
  sim: number;
  drift: number;
}

/** SimpleStatus */
export interface SimpleStatus {
  status: string;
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

/** SystemReport */
export interface SystemReport {
  uptime: string;
  startTime: string;
  cache: {
  hitRate: number;
  totalHits: number;
  totalMisses: number;
  byType: Record<string, unknown>;
};
  adapters: Record<string, unknown>;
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
  tasks: Record<string, unknown>;
}

/** ToolFreshnessReport */
export interface ToolFreshnessReport {
  checkedAt: string;
  accountId: string;
  summary: FreshnessSummary;
  sessions: SessionFreshness[];
}

/** Watchlist */
export interface Watchlist {
  market: string;
  stocks: string[];
}
