import { useParams } from 'react-router-dom'
import { api, type PaymentDetail } from '../api'
import { formatAmount, formatTime, parseAmount } from '../format'
import { label, PAYMENT_STATUS, REFUND_STATUS } from '../labels'
import { Action, address, ErrorBox, Fields, Status, Table, text, useLoad } from '../ui'

export function PaymentDetailPage() {
  const { paymentKey = '' } = useParams()
  const path = `/payments/${encodeURIComponent(paymentKey)}`
  const { data, error, reload } = useLoad<PaymentDetail>(path)
  if (!data) return error ? <ErrorBox error={error} /> : <p>불러오는 중…</p>
  const p = data.payment
  const available = (BigInt(p.amount) - BigInt(p.refundReserved)).toString()
  const refundBlocked = !['APPROVED', 'PARTIAL_REFUNDED'].includes(p.status)
    ? '승인 또는 부분 환불 상태의 결제만 환불할 수 있습니다.'
    : available === '0' ? '환불할 수 있는 금액이 없습니다.' : undefined

  return (
    <>
      <h1>결제 {p.paymentKey}</h1>
      <Fields items={[
        ['상태', <Status labels={PAYMENT_STATUS} code={p.status} />],
        ['가맹점', p.merchantId],
        ['주문번호', p.orderNo],
        ['금액', formatAmount(p.amount)],
        ['수수료', formatAmount(p.feeAmount)],
        ['환불(예약 포함)', formatAmount(p.refundReserved)],
        ['입금 주소', <code>{p.depositAddress}</code>],
        ['생성(KST)', formatTime(p.createdAt)],
        ['만료(KST)', formatTime(p.expiresAt)],
        ['승인(KST)', formatTime(p.approvedAt)],
      ]} />
      <div className="actions">
        <Action
          text="환불 요청" disabledReason={refundBlocked} onDone={reload}
          fields={<>
            <label>환불 금액 (최대 {formatAmount(available)})<input name="amount" inputMode="decimal" required /></label>
            <label>받는 주소<input name="toAddress" required /></label>
            <label>사유(선택)<input name="reason" maxLength={200} /></label>
          </>}
          confirm={(f) => {
            const amount = parseAmount(text(f, 'amount'))
            if (BigInt(amount) > BigInt(available)) throw new Error(`환불 가능 금액 ${formatAmount(available)}을(를) 넘습니다.`)
            return <>
              <Fields items={[['환불 금액', formatAmount(amount)], ['받는 주소', <code>{address(f, 'toAddress')}</code>], ['사유', text(f, 'reason') || '-']]} />
              <p>승인 통제 대상이 아니면 바로 전송하며 되돌릴 수 없습니다.</p>
            </>
          }}
          run={async (f, requestKey) => {
            const r = await api<{ refundKey: string; status: string }>(
              'POST', `${path}/refunds`,
              { amount: parseAmount(text(f, 'amount')), toAddress: address(f, 'toAddress'), reason: text(f, 'reason') || null },
              { 'Idempotency-Key': requestKey },
            )
            return `환불 ${r.refundKey}: ${label(REFUND_STATUS, r.status)}`
          }}
        />
      </div>

      <h2>상태 이력</h2>
      <Table rows={data.history} rowKey={(_, i) => i} columns={[
        { head: '시각(KST)', cell: (h) => formatTime(h.createdAt) },
        { head: '이전', cell: (h) => h.fromStatus ? <Status labels={PAYMENT_STATUS} code={h.fromStatus} /> : '-' },
        { head: '이후', cell: (h) => <Status labels={PAYMENT_STATUS} code={h.toStatus} /> },
        { head: '사유', cell: (h) => h.reason ?? '-' },
        { head: '수행자', cell: (h) => h.actor },
      ]} />

      <h2>분개</h2>
      <Table
        rows={data.journals.flatMap((j, ji) => j.entries.map((e, ei) => ({ j, e, key: `${ji}-${ei}` })))} rowKey={(r) => r.key}
        columns={[
          { head: '시각(KST)', cell: ({ j }) => formatTime(j.createdAt) },
          { head: '분개', cell: ({ j }) => j.txnType },
          { head: '원천', cell: ({ j }) => `${j.refType} ${j.refId}` },
          { head: '계정', cell: ({ e }) => e.account },
          { head: '차변', num: true, cell: ({ e }) => e.side === 'DR' ? formatAmount(e.amount) : '' },
          { head: '대변', num: true, cell: ({ e }) => e.side === 'CR' ? formatAmount(e.amount) : '' },
        ]}
      />

      <h2>환불</h2>
      <Table rows={data.refunds} rowKey={(r) => r.refundKey} columns={[
        { head: '환불', cell: (r) => r.refundKey },
        { head: '금액', num: true, cell: (r) => formatAmount(r.amount) },
        { head: '환급 수수료', num: true, cell: (r) => formatAmount(r.feeRefund) },
        { head: '상태', cell: (r) => <Status labels={REFUND_STATUS} code={r.status} /> },
        { head: '받는 주소', cell: (r) => <code>{r.toAddress}</code> },
        { head: '사유', cell: (r) => r.reason ?? '-' },
        { head: '요청자', cell: (r) => r.requestedBy },
        { head: '승인자', cell: (r) => r.approvedBy ?? '-' },
        { head: '요청(KST)', cell: (r) => formatTime(r.createdAt) },
        { head: '완료(KST)', cell: (r) => formatTime(r.completedAt) },
      ]} />

      <h2>온체인 전송</h2>
      <Table rows={data.transfers} rowKey={(_, i) => i} columns={[
        { head: '트랜잭션', cell: (t) => <code>{t.txHash}</code> },
        { head: '구분', cell: (t) => t.direction },
        { head: '금액', num: true, cell: (t) => formatAmount(t.amount) },
        { head: '상태', cell: (t) => t.status },
        { head: '블록', num: true, cell: (t) => t.blockNumber },
        { head: '보낸 주소', cell: (t) => <code>{t.fromAddress}</code> },
        { head: '받은 주소', cell: (t) => <code>{t.toAddress}</code> },
        { head: '감지(KST)', cell: (t) => formatTime(t.createdAt) },
      ]} />
    </>
  )
}
