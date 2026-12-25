/** 백오피스 API(설계 6.4) 응답. 금액은 최소 단위 정수 문자열이고 시각은 UTC 순간이다. */
export interface Page<T> { items: T[]; nextCursor: string | null }

export interface PaymentRow {
  paymentKey: string; merchantId: number; orderNo: string; amount: string; feeAmount: string; refundReserved: string
  status: string; depositAddress: string; expiresAt: string; approvedAt: string | null; createdAt: string
}
export interface PaymentDetail {
  payment: PaymentRow
  history: { fromStatus: string | null; toStatus: string; reason: string | null; actor: string; createdAt: string }[]
  journals: {
    txnType: string; refType: string; refId: number; attempt: number; createdAt: string
    entries: { account: string; merchantId: number | null; side: string; amount: string }[]
  }[]
  refunds: {
    refundKey: string; amount: string; feeRefund: string; toAddress: string; reason: string | null; status: string
    requestedBy: string; approvedBy: string | null; createdAt: string; completedAt: string | null
  }[]
  transfers: {
    txHash: string; fromAddress: string; toAddress: string; amount: string; direction: string; status: string; blockNumber: number; createdAt: string
  }[]
}
export interface Approval {
  id: number; actionType: string; targetType: string; targetId: number; payload: Record<string, unknown>
  status: string; requestedBy: number; decidedBy: number | null; decidedAt: string | null; createdAt: string
}
export interface Mismatch {
  id: number; type: string; merchantId: number | null; paymentId: number | null; paymentKey: string | null; diffAmount: string; status: string
  assignee: string | null; resolutionType: string | null; resolutionNote: string | null; resolvedAt: string | null; createdAt: string
}
export interface Settlement {
  id: number; merchantId: number; settleDate: string; approvedAmount: string; refundedAmount: string; feeAmount: string
  carryInAmount: string; payoutAmount: string; status: string
}
export interface SettlementItem { id: number; itemType: string; itemId: number; paymentKey: string | null; amount: string; feeAmount: string }
export interface SettlementDetail { settlement: Settlement; items: Page<SettlementItem> }
export interface BatchExecution {
  executionId: number; jobName: string; base: string | null; trigger: string | null; requestedBy: string | null
  status: string; exitCode: string | null; exitMessage: string | null; startTime: string | null; endTime: string | null
  readCount: number; writeCount: number
}
export interface BatchResult { executionId: number; status: string; readCount: number; writeCount: number }
export interface Merchant {
  id: number; name: string; feeRateBps: number; settlementAddress: string; apiKeyPrefix: string; webhookUrl: string | null; settlementHold: boolean
}
export interface StuckWithdrawal {
  id: number; sourceType: string; sourceId: number; toAddress: string; amount: string; nonce: number | null; txHash: string | null
  status: string; attempt: number; resendCount: number; resendable: boolean; createdAt: string; updatedAt: string
}
export interface DeadLetter {
  position: string; eventId: string | null; type: string | null; topic: string; aggregateKey: string | null; consumerGroup: string | null
  error: string | null; body: string; failedAt: string
}
export interface DashboardSummary {
  days: { date: string; approvedCount: number; approvedAmount: string; refundedCount: number; refundedAmount: string }[]
  unresolvedMismatches: { type: string; count: number }[]
  pendingSettlementCount: number; pendingSettlementAmount: string; chainLagBlocks: number | null; secondsSinceScan: number | null
}

export interface Session { token: string; adminId: number; loginId: string; role: string }

const STORAGE = 'stablepg.admin.session'
let session: Session | null = read()
const listeners = new Set<() => void>()

function read(): Session | null {
  try {
    return JSON.parse(sessionStorage.getItem(STORAGE) ?? 'null') as Session | null
  } catch {
    return null
  }
}

/** 로그인 정보. 탭을 닫으면 사라지도록 sessionStorage에만 둔다. */
export const sessionStore = {
  get: () => session,
  set(next: Session | null) {
    session = next
    if (next) sessionStorage.setItem(STORAGE, JSON.stringify(next))
    else sessionStorage.removeItem(STORAGE)
    listeners.forEach((l) => l())
  },
  subscribe(listener: () => void) {
    listeners.add(listener)
    return () => { listeners.delete(listener) }
  },
}

export class ApiError extends Error {
  constructor(readonly status: number, readonly code: string, message: string, readonly traceId?: string) {
    super(message)
  }
}

export async function api<T>(method: string, path: string, body?: unknown, headers: Record<string, string> = {}): Promise<T> {
  const token = session?.token
  let response: Response
  try {
    response = await fetch(`/admin/v1${path}`, {
      method,
      headers: {
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
        ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
        ...headers,
      },
      body: body === undefined ? undefined : JSON.stringify(body),
    })
  } catch {
    throw new ApiError(0, 'NETWORK', unknownOutcome(method, '서버에 연결하지 못했습니다.'))
  }
  const text = await response.text()
  let json: unknown
  try {
    json = text ? JSON.parse(text) : undefined
  } catch {
    json = undefined
  }
  if (!response.ok) {
    // 만료됐거나 지워진 계정의 토큰이면 로그인 화면으로 돌아간다. 그 사이 다시 로그인했으면 새 세션은 건드리지 않는다.
    if (response.status === 401 && token && session?.token === token) sessionStore.set(null)
    const error = json as { code?: string; message?: string; traceId?: string } | undefined
    const message = error?.message ?? unknownOutcome(method, `서버 오류(HTTP ${response.status})`)
    throw new ApiError(response.status, error?.code ?? 'UNKNOWN', message, error?.traceId)
  }
  return json as T
}

const unknownOutcome = (method: string, message: string) =>
  method === 'GET' ? message : `${message} 요청이 처리됐는지 알 수 없으니, 다시 시도하기 전에 목록에서 상태를 확인하세요.`

export function query(params: Record<string, string | null | undefined>): string {
  const q = new URLSearchParams()
  for (const [k, v] of Object.entries(params)) if (v) q.set(k, v)
  const text = q.toString()
  return text ? `?${text}` : ''
}
