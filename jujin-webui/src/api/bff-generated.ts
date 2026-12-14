// 由 scripts/gen-api-types.mjs 从 contracts/external-app.openapi.json 生成，请勿手改。
// 修改外部契约请改 contracts/external-app.openapi.json，再 npm run gen:bff-api。

/** AuthProfile */
export interface AuthProfile {
  userId: string;
  accountId: string;
  username: string;
}

/** AuthTokenRequest */
export interface AuthTokenRequest {
  username: string;
  password: string;
}

/** Bill */
export interface Bill {
  id?: string;
  accountId?: string;
  sessionId?: string;
  turnId?: string;
  amount?: number;
  currency?: string;
  status?: "PENDING" | "SETTLED" | "FAILED" | "REFUNDED";
  createdAt?: string;
  settledAt?: string | null;
  attempts?: number;
  nextAttemptAt?: string | null;
  lastError?: string;
}

/** HostAuth */
export interface HostAuth {
  mode: "none" | "bearer";
  login?: string;
  refresh?: string;
  logout?: string;
  me?: string;
}

/** HostLimits */
export interface HostLimits {
  maxDiagnosisCodes?: number;
}

/** HostProfile */
export interface HostProfile {
  schemaVersion: number;
  host: "local" | "cloud";
  apiBase: string;
  auth: HostAuth;
  sse: HostSse;
  capabilities: string[];
  limits: HostLimits;
  server: HostServer;
}

/** HostServer */
export interface HostServer {
  version?: string;
}

/** HostSse */
export interface HostSse {
  events: string;
  auth: "none" | "bearer";
}

/** RefreshTokenRequest */
export interface RefreshTokenRequest {
  refreshToken: string;
}

/** TokenPair */
export interface TokenPair {
  accessToken: string;
  tokenType: string;
  expiresIn: number;
  refreshToken: string;
  userId: string;
  accountId: string;
}

/** Topup */
export interface Topup {
  id: string;
  accountId: string;
  provider: string;
  channel?: string | null;
  amount: number;
  currency: string;
  status: "PENDING" | "PAID" | "REFUNDING" | "REFUNDED" | "FAILED" | "CANCELLED";
  idempotencyKey: string;
  providerRef?: string | null;
  payUrl?: string | null;
  refundRef?: string | null;
  refundedAt?: string | null;
  createdAt?: string;
  paidAt?: string | null;
}

/** Wallet */
export interface Wallet {
  accountId: string;
  currency: string;
  balance: number;
  updatedAt: string;
}

/** WalletTransaction */
export interface WalletTransaction {
  id?: string;
  accountId?: string;
  type?: string;
  amount?: number;
  currency?: string;
  balanceAfter?: number;
  reference?: string;
  createdAt?: string;
}
