import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter } from 'react-router-dom'
import { beforeEach, expect, it, vi } from 'vitest'
import { sessionStore } from './api'
import { App } from './App'

interface Call { method: string; path: string; body: unknown; headers: Record<string, string> }
type Reply = unknown | { status: number; body: unknown }

const calls: Call[] = []
let routes: Record<string, (call: Call) => Reply>
const page = (items: unknown[], nextCursor: string | null = null) => ({ items, nextCursor })
const fail = (status: number, code: string, message: string) => ({ status, body: { code, message, traceId: 'T1' } })
const sent = (method: string) => calls.filter((c) => c.method === method)

beforeEach(() => {
  calls.length = 0
  routes = {}
  vi.stubGlobal('fetch', vi.fn(async (url: string, init: RequestInit) => {
    const call: Call = {
      method: init.method!, path: url.replace('/admin/v1', ''), headers: init.headers as Record<string, string>,
      body: init.body ? JSON.parse(init.body as string) : undefined,
    }
    calls.push(call)
    const route = routes[`${call.method} ${call.path.split('?')[0]}`]
    if (!route) throw new Error(`준비하지 않은 요청: ${call.method} ${call.path}`)
    const reply = await route(call) as { status?: unknown; body?: unknown }
    return typeof reply?.status === 'number'
      ? new Response(JSON.stringify(reply.body), { status: reply.status })
      : new Response(JSON.stringify(reply))
  }))
})

function open(path: string, role = 'OPERATOR') {
  sessionStore.set({ token: 'test-token', adminId: 7, loginId: 'tester', role })
  render(<MemoryRouter initialEntries={[path]}><App /></MemoryRouter>)
  return userEvent.setup()
}
const button = (name: string, scope: HTMLElement = document.body) => within(scope).findByRole('button', { name })
const dialog = () => screen.findByRole('dialog')

const payment = {
  paymentKey: 'PAY1', merchantId: 3, orderNo: 'ORD-1', amount: '250000000', feeAmount: '2500000', refundReserved: '100000000', status: 'PARTIAL_REFUNDED',
  depositAddress: '0xdep', expiresAt: '2026-12-15T00:15:00Z', approvedAt: '2026-12-15T00:01:00Z', createdAt: '2026-12-15T00:00:00Z',
}
const detail = {
  payment,
  history: [{ fromStatus: 'APPROVED', toStatus: 'PARTIAL_REFUNDED', reason: '이력 사유', actor: 'SYSTEM', createdAt: '2026-12-15T00:05:00Z' }],
  journals: [{
    txnType: 'PAYMENT_APPROVED', refType: 'PAYMENT', refId: 1, attempt: 0, createdAt: '2026-12-15T00:01:00Z',
    entries: [{ account: 'DEPOSIT_ASSET', merchantId: null, side: 'DR', amount: '250000000' }, { account: 'FEE_REVENUE', merchantId: 3, side: 'CR', amount: '2500000' }],
  }],
  refunds: [{
    refundKey: 'REF1', amount: '100000000', feeRefund: '1000000', toAddress: '0xbuyer', reason: null, status: 'COMPLETED', requestedBy: 'MERCHANT',
    approvedBy: null, createdAt: '2026-12-15T00:03:00Z', completedAt: '2026-12-15T00:05:00Z',
  }],
  transfers: [{
    txHash: '0xhash', fromAddress: '0xa', toAddress: '0xdep', amount: '250000000', direction: 'DEPOSIT', status: 'CONFIRMED', blockNumber: 42, createdAt: '2026-12-15T00:00:30Z',
  }],
}
const ADDRESS = `0x${'ab'.repeat(20)}`
const settlement = {
  id: 5, merchantId: 3, settleDate: '2026-12-14', approvedAmount: '1', refundedAmount: '0', feeAmount: '0', carryInAmount: '-1500000', payoutAmount: '297000000', status: 'HELD',
}
const mismatch = {
  id: 9, type: 'OVERPAYMENT', merchantId: 3, paymentId: 1, paymentKey: 'PAY1', diffAmount: '5000000', status: 'INVESTIGATING', assignee: 'ADMIN:7',
  resolutionType: null, resolutionNote: null, resolvedAt: null, createdAt: '2026-12-15T00:00:00Z',
}

it('로그인하면 받은 토큰으로 조회하고, 401을 받으면 로그인 화면으로 돌아간다', async () => {
  sessionStore.set(null)
  routes['POST /auth/login'] = () => ({ accessToken: 'issued', adminId: 1, loginId: 'op', role: 'OPERATOR' })
  routes['GET /payments'] = () => page([])
  render(<MemoryRouter><App /></MemoryRouter>)
  const user = userEvent.setup()
  await user.type(screen.getByLabelText('로그인 아이디'), 'op')
  await user.type(screen.getByLabelText('비밀번호'), 'typed-password')
  await user.click(await button('로그인'))
  await screen.findByText('조건에 맞는 항목이 없습니다.')
  expect(sent('GET')[0]!.headers.Authorization).toBe('Bearer issued')

  routes['GET /payments'] = () => fail(401, 'UNAUTHORIZED', '로그인이 필요합니다.')
  await user.click(await button('새로고침'))
  expect(await screen.findByLabelText('비밀번호')).toBeTruthy()
  expect(sessionStorage.length).toBe(0)
})

it('TC-ADM-02 검색 조건을 서버에 보내고, 다음 페이지는 커서로 넘기며, 조건이 바뀌면 첫 페이지부터 읽는다', async () => {
  routes['GET /payments'] = ({ path }) => path.includes('cursor=c1') ? page([{ ...payment, paymentKey: 'PAY2' }]) : page([payment], 'c1')
  const user = open('/payments?from=2026-12-15T09:00&merchantId=3&status=APPROVED&orderNo=ORD-1')
  await screen.findByText('PAY1')
  const first = new URLSearchParams(sent('GET')[0]!.path.split('?')[1])
  expect(Object.fromEntries(first)).toEqual({ from: '2026-12-15T00:00:00.000Z', merchantId: '3', status: 'APPROVED', orderNo: 'ORD-1' })

  await user.click(await button('다음'))
  await screen.findByText('PAY2')
  expect(screen.queryByText('PAY1')).toBeNull()

  await user.type(screen.getByLabelText('트랜잭션 해시'), '0xabc')
  await user.click(await button('검색'))
  await screen.findByText('PAY1')
  const last = sent('GET').at(-1)!.path
  expect(last).toContain('txHash=0xabc')
  expect(last).not.toContain('cursor')
})

it('TC-ADM-03 부분 환불된 결제의 상태 이력, 분개, 환불, 온체인 전송을 모두 보여 준다', async () => {
  routes['GET /payments/PAY1'] = () => detail
  open('/payments/PAY1')
  for (const text of ['이력 사유', 'PAYMENT_APPROVED', 'REF1', '0xhash']) expect((await screen.findAllByText(text)).length).toBeGreaterThan(0)
  const cells = (account: string) => within(screen.getByText(account).closest('tr')!).getAllByRole('cell').map((c) => c.textContent)
  expect(cells('DEPOSIT_ASSET').slice(-2)).toEqual(['250', ''])
  expect(cells('FEE_REVENUE').slice(-2)).toEqual(['', '2.5'])
})

it('환불 금액은 최소 단위 문자열로 보내고, 실패 뒤 다시 보내도 같은 멱등키를 쓴다', async () => {
  let attempt = 0
  routes['GET /payments/PAY1'] = () => detail
  routes['POST /payments/PAY1/refunds'] = () => {
    if (attempt++ === 0) throw new TypeError('network')
    return { refundKey: 'REF2', status: 'PENDING_APPROVAL' }
  }
  const user = open('/payments/PAY1')
  await user.click(await button('환불 요청'))
  const d = await dialog()
  await user.type(within(d).getByLabelText(/환불 금액/), '150.000001')
  await user.type(within(d).getByLabelText('받는 주소'), ADDRESS)
  await user.click(await button('다음', d))
  expect(within(d).getByRole('alert').textContent).toContain('넘습니다')
  await user.clear(within(d).getByLabelText(/환불 금액/))
  await user.type(within(d).getByLabelText(/환불 금액/), '12.5')
  await user.click(await button('다음', d))
  expect(sent('POST')).toHaveLength(0)

  await user.click(await button('실행', d))
  expect((await within(d).findByRole('alert')).textContent).toContain('처리됐는지 알 수 없으니')
  await user.click(await button('실행', d))
  expect((await within(d).findByRole('status')).textContent).toBe('환불 REF2: 승인 대기')
  const [a, b] = sent('POST')
  expect(a!.body).toEqual({ amount: '12500000', toAddress: ADDRESS, reason: null })
  expect(b!.body).toEqual(a!.body)
  expect(a!.headers['Idempotency-Key']).toMatch(/^[0-9a-f]{32}$/)
  expect(b!.headers['Idempotency-Key']).toBe(a!.headers['Idempotency-Key'])
})

it('운영자에게 승인·반려 버튼을 비활성화해 이유를 보이고, 본인이 올린 요청의 결과를 보여 준다', async () => {
  routes['GET /approvals/mine'] = () => page([
    { id: 4, actionType: 'SETTLEMENT_RELEASE', targetType: 'SETTLEMENT', targetId: 2, payload: { payoutAmount: '29700000' }, status: 'REJECTED',
      requestedBy: 7, decidedBy: 2, decidedAt: '2026-12-15T01:00:00Z', createdAt: '2026-12-15T00:00:00Z' },
  ])
  open('/approvals')
  expect((await button('승인') as HTMLButtonElement).disabled).toBe(true)
  expect((await button('반려') as HTMLButtonElement).disabled).toBe(true)
  expect(screen.getAllByText('승인자 권한이 필요합니다.')).toHaveLength(2)
  const mine = (await screen.findByText('정산 보류 해제')).closest('tr')!.textContent
  for (const text of ['29.7', '반려', 'ADMIN:2', '2026-12-15 10:00:00']) expect(mine).toContain(text)
  expect(calls.every((c) => c.path === '/approvals/mine')).toBe(true)
})

it('승인은 확인을 거쳐야 실행되고, 본인이 요청한 건은 이유와 함께 비활성화된다', async () => {
  const approval = { id: 1, actionType: 'REFUND', targetType: 'REFUND', targetId: 1, payload: { amount: '1000000000' }, status: 'PENDING', requestedBy: 0, createdAt: '2026-12-15T00:00:00Z' }
  let pending = [approval, { ...approval, id: 2, requestedBy: 7 }]
  routes['GET /approvals'] = () => page(pending)
  routes['GET /approvals/mine'] = () => page([])
  routes['POST /approvals/1/approve'] = () => { pending = pending.slice(1); return { ...approval, status: 'APPROVED' } }
  const user = open('/approvals', 'APPROVER')
  const [mine, own] = (await screen.findAllByRole('button', { name: '승인' })) as HTMLButtonElement[]
  expect(own!.disabled).toBe(true)
  expect(screen.getAllByText('본인이 요청한 건은 처리할 수 없습니다.')).toHaveLength(2)

  await user.click(mine!)
  const d = await dialog()
  expect(d.textContent).toContain('1,000')
  expect(d.textContent).toContain('되돌릴 수 없습니다')
  await user.click(await button('취소', d))
  expect(sent('POST')).toHaveLength(0)

  await user.click(mine!)
  await user.click(await button('실행', await dialog()))
  await user.click(await button('닫기'))
  await waitFor(() => expect(screen.getAllByRole('button', { name: '승인' })).toHaveLength(1))
})

it('TC-ADM-06 유형과 상태로 거르고, 담당자를 지정해 해결하면 기본 목록에서 빠진다', async () => {
  let current = { ...mismatch, status: 'OPEN', assignee: null as string | null }
  routes['GET /mismatches'] = () => page(current.status === 'RESOLVED' ? [] : [current])
  routes['POST /mismatches/9/assign'] = ({ body }) => (current = { ...current, status: 'INVESTIGATING', assignee: (body as { assignee: string }).assignee })
  routes['POST /mismatches/9/resolve'] = () => (current = { ...current, status: 'RESOLVED' })
  const user = open('/mismatches?type=OVERPAYMENT')
  expect((await button('해결') as HTMLButtonElement).disabled).toBe(true)
  expect(sent('GET')[0]!.path).toBe('/mismatches?type=OVERPAYMENT')
  expect(screen.getByRole('link', { name: 'PAY1' }).getAttribute('href')).toBe('/payments/PAY1')

  await user.click(await button('담당자 지정'))
  await user.click(await button('다음', await dialog()))
  await user.click(await button('실행', await dialog()))
  await user.click(await button('닫기'))
  await waitFor(async () => expect((await button('해결') as HTMLButtonElement).disabled).toBe(false))
  expect(sent('POST')[0]!.body).toEqual({ assignee: 'ADMIN:7' })

  await user.click(await button('해결'))
  const d = await dialog()
  await user.selectOptions(within(d).getByLabelText('조치'), 'REFUND')
  await user.type(within(d).getByLabelText('환불 받을 주소'), ADDRESS)
  await user.type(within(d).getByLabelText('사유'), '구매자 확인')
  await user.click(await button('다음', d))
  expect(sent('POST')).toHaveLength(1)
  await user.click(await button('실행', d))
  await user.click(await button('닫기'))
  expect(sent('POST')[1]!.body).toEqual({ resolutionType: 'REFUND', note: '구매자 확인', refundAddress: ADDRESS })
  await screen.findByText('조건에 맞는 항목이 없습니다.')
})

it('TC-ADM-07 정산 상태에 따라 해제 요청과 지급 재시도를 열고, 서버가 거부하면 이유를 보여 준다', async () => {
  let current = settlement
  routes['GET /settlements/5'] = () => ({ settlement: current, items: page([{ id: 1, itemType: 'REFUND', itemId: 8, paymentKey: 'PAY1', amount: '1', feeAmount: '0' }]) })
  routes['POST /settlements/5/release'] = () => ({ approvalId: 11 })
  routes['POST /settlements/5/retry-payout'] = () => fail(409, 'INVALID_STATUS', '이미 다시 보냈습니다.')
  const user = open('/settlements/5')
  expect((await button('지급 재시도') as HTMLButtonElement).disabled).toBe(true)
  expect(screen.getByText('지급이 실패한 정산만 다시 보낼 수 있습니다.')).toBeTruthy()
  expect(screen.getByText('-1.5')).toBeTruthy()
  expect(screen.getByRole('link', { name: 'PAY1' }).getAttribute('href')).toBe('/payments/PAY1')
  await user.click(await button('보류 해제 요청'))
  await user.click(await button('실행', await dialog()))
  expect((await screen.findByRole('status')).textContent).toContain('11번')
  current = { ...settlement, status: 'PAYOUT_FAILED' }
  await user.click(await button('닫기'))

  await waitFor(async () => expect((await button('지급 재시도') as HTMLButtonElement).disabled).toBe(false))
  await user.click(await button('지급 재시도'))
  const d = await dialog()
  expect(d.textContent).toContain('297')
  await user.click(await button('실행', d))
  expect((await within(d).findByRole('alert')).textContent).toContain('이미 다시 보냈습니다.')
})

it('TC-ADM-08 실행 이력에 시각, 처리 건수, 결과를 보이고 실패한 실행만 재시작하며, 멈춘 실행 정리는 승인자만 한다', async () => {
  const row = {
    executionId: 21, jobName: 'settlementJob', base: '2026-12-14', trigger: 'MANUAL', requestedBy: 'ADMIN:7', status: 'FAILED', exitCode: 'FAILED', exitMessage: 'boom',
    startTime: '2026-12-14T16:00:00Z', endTime: '2026-12-14T16:01:00Z', readCount: 123, writeCount: 45,
  }
  routes['GET /batch/executions'] = () => page([row, { ...row, executionId: 20, status: 'STARTED', endTime: null }])
  routes['POST /batch/executions/21/restart'] = () => ({ executionId: 22, status: 'COMPLETED', readCount: 3, writeCount: 3 })
  const user = open('/batches')
  const [failed, running] = (await screen.findAllByRole('row')).slice(1)
  for (const text of ['2026-12-15 01:00:00', '2026-12-15 01:01:00', '123', '45', 'FAILED', '수동 ADMIN:7']) expect(failed!.textContent).toContain(text)
  expect((await button('재시작', running) as HTMLButtonElement).disabled).toBe(true)
  expect((await button('멈춘 실행 정리', running) as HTMLButtonElement).disabled).toBe(true)
  expect(within(running!).getByText('승인자 권한이 필요합니다.')).toBeTruthy()

  await user.click(await button('재시작', failed))
  await user.click(await button('실행', await dialog()))
  expect((await screen.findByRole('status')).textContent).toBe('실행 22: COMPLETED (읽기 3, 쓰기 3)')
})

it('가맹점은 바뀐 항목만 보내고, 재발급한 API 키는 닫으면 사라진다', async () => {
  const merchant = { id: 3, name: '상점', feeRateBps: 100, settlementAddress: ADDRESS, apiKeyPrefix: 'pk_1', webhookUrl: 'http://hook', settlementHold: false }
  routes['GET /merchants'] = () => page([merchant])
  routes['PATCH /merchants/3'] = () => merchant
  routes['POST /merchants/3/api-keys/rotate'] = () => ({ merchantId: 3, apiKeyPrefix: 'new', apiKey: 'one-time-value' })
  const user = open('/merchants')
  await user.click(await button('수정'))
  const d = await dialog()
  await user.clear(within(d).getByLabelText(/수수료율/))
  await user.type(within(d).getByLabelText(/수수료율/), '150')
  await user.click(await button('다음', d))
  expect(d.textContent).toContain('1.00% → 1.50%')
  await user.click(await button('실행', d))
  await user.click(await button('닫기'))
  expect(sent('PATCH')[0]!.body).toEqual({ feeRateBps: 150 })

  await user.click(await button('API 키 재발급'))
  await user.click(await button('실행', await dialog()))
  expect(await screen.findByText('one-time-value')).toBeTruthy()
  await user.click(await button('닫기'))
  expect(screen.queryByText('one-time-value')).toBeNull()
})

it('TC-ADM-12 DLQ 이벤트를 조회하고 재처리하면 목록에서 빠지며, 본문을 읽을 수 없는 이벤트는 재처리할 수 없다', async () => {
  const letter = {
    position: '1:stablepg.payment:0:5', eventId: 'ev-1', type: 'payment.approved', topic: 'stablepg.payment', aggregateKey: 'PAY1',
    consumerGroup: 'stat-aggregator', error: 'IllegalStateException: 집계 실패', body: '{"eventId":"ev-1"}', failedAt: '2026-12-15T00:00:00Z',
  }
  let items: unknown[] = [letter, { ...letter, position: '0:stablepg.payment:0:4', eventId: null, type: null, body: '깨진 본문' }]
  routes['GET /dlq'] = () => page(items)
  routes['POST /dlq/ev-1/reprocess'] = () => { items = items.slice(1); return { eventId: 'ev-1', topic: 'stablepg.payment', consumerGroups: ['stat-aggregator'] } }
  const user = open('/dlq')
  const [good, broken] = (await screen.findAllByRole('row')).slice(1)
  for (const text of ['payment.approved', 'ev-1', 'stat-aggregator', '집계 실패', '2026-12-15 09:00:00']) expect(good!.textContent).toContain(text)
  expect((await button('재처리', broken) as HTMLButtonElement).disabled).toBe(true)

  await user.click(await button('재처리', good))
  expect(sent('POST')).toHaveLength(0)
  await user.click(await button('실행', await dialog()))
  expect((await screen.findByRole('status')).textContent).toContain('다시 발행했습니다')
  await user.click(await button('닫기'))
  await waitFor(() => expect(screen.queryByText('ev-1')).toBeNull())
  expect(sent('POST')).toHaveLength(1)
})

it('CHN-07 오래 확정되지 않은 출금을 보여 주고, 확인을 거쳐 재전송하며, 서명 전 출금은 비활성화한다', async () => {
  const w = {
    id: 31, sourceType: 'SETTLEMENT', sourceId: 5, toAddress: ADDRESS, amount: '297000000', nonce: 7, txHash: '0xold', status: 'SENT', attempt: 1,
    resendCount: 0, resendable: true, createdAt: '2026-12-15T00:00:00Z', updatedAt: '2026-12-15T00:00:10Z',
  }
  let items = [w, { ...w, id: 32, nonce: null, txHash: null, status: 'REQUESTED', resendable: false }]
  routes['GET /withdrawals'] = () => page(items)
  routes['POST /withdrawals/31/resend'] = () => { items = items.slice(1); return { id: 31, nonce: 7, previousTxHash: '0xold', txHash: '0xnew' } }
  const user = open('/withdrawals')
  const [stuck, unsigned] = (await screen.findAllByRole('row')).slice(1)
  for (const text of ['정산 지급 5', '297', '0xold', '전송됨']) expect(stuck!.textContent).toContain(text)
  expect((await button('수수료 올려 재전송', unsigned) as HTMLButtonElement).disabled).toBe(true)

  await user.click(await button('수수료 올려 재전송', stuck))
  const d = await dialog()
  expect(d.textContent).toContain('같은 nonce(7)')
  expect(sent('POST')).toHaveLength(0)
  await user.click(await button('실행', d))
  expect((await within(d).findByRole('status')).textContent).toContain('0xnew')
  await user.click(await button('닫기'))
  await waitFor(() => expect(screen.queryByText('0xold')).toBeNull())
})

it('ADM-10 대시보드에 거래액, 불일치, 정산 대기 금액, 체인 지연을 보이고, 모르는 지연은 0으로 보이지 않는다', async () => {
  const day = { date: '2026-12-15', approvedCount: 2, approvedAmount: '1234500000', refundedCount: 1, refundedAmount: '1000000' }
  let chain: { chainLagBlocks: number | null; secondsSinceScan: number | null } = { chainLagBlocks: 4, secondsSinceScan: 2 }
  routes['GET /dashboard/summary'] = () => ({
    days: [day, { ...day, date: '2026-12-14', approvedAmount: '0' }], unresolvedMismatches: [{ type: 'OVERPAYMENT', count: 2 }, { type: 'LATE_DEPOSIT', count: 1 }],
    pendingSettlementCount: 3, pendingSettlementAmount: '297000000', ...chain,
  })
  const user = open('/dashboard')
  const value = async (name: string) => (await screen.findByText(name)).nextElementSibling!.textContent
  expect(await value('오늘 거래액')).toBe('1,234.5 (2건)')
  expect(await value('미해결 불일치')).toBe('3건')
  expect(await value('정산 대기 금액')).toBe('297 (3건)')
  expect(await value('체인 지연')).toBe('4블록')
  expect(screen.getByRole('link', { name: '과다 입금' }).getAttribute('href')).toBe('/mismatches?type=OVERPAYMENT')

  chain = { chainLagBlocks: null, secondsSinceScan: null }
  await user.click(await button('새로고침'))
  await waitFor(async () => expect(await value('체인 지연')).toBe('아직 모름'))
})
