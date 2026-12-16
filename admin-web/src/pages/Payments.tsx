import { Link, useSearchParams } from 'react-router-dom'
import type { PaymentRow } from '../api'
import { formatAmount, formatTime, kstToInstant } from '../format'
import { PAYMENT_STATUS } from '../labels'
import { Filters, PagedTable, Select, Status } from '../ui'

export function Payments() {
  const [params] = useSearchParams()
  const time = (name: string) => { const v = params.get(name); return v && !Number.isNaN(Date.parse(v)) ? kstToInstant(v) : null }
  return (
    <>
      <h1>결제</h1>
      <Filters>
        {(value) => (
          <>
            <label>생성 시각부터(KST)<input type="datetime-local" name="from" defaultValue={value('from')} /></label>
            <label>생성 시각 이전(KST)<input type="datetime-local" name="to" defaultValue={value('to')} /></label>
            <label>가맹점 ID<input name="merchantId" inputMode="numeric" pattern="\d+" defaultValue={value('merchantId')} /></label>
            <Select name="status" text="상태" labels={PAYMENT_STATUS} value={value('status')} />
            <label>주문번호<input name="orderNo" defaultValue={value('orderNo')} /></label>
            <label>트랜잭션 해시<input name="txHash" size={30} defaultValue={value('txHash')} /></label>
          </>
        )}
      </Filters>
      <PagedTable<PaymentRow>
        path="/payments"
        params={{
          from: time('from'), to: time('to'), merchantId: params.get('merchantId'), status: params.get('status'),
          orderNo: params.get('orderNo'), txHash: params.get('txHash'),
        }}
        rowKey={(p) => p.paymentKey}
        columns={() => [
          { head: '결제', cell: (p) => <Link to={`/payments/${p.paymentKey}`}>{p.paymentKey}</Link> },
          { head: '가맹점', cell: (p) => p.merchantId },
          { head: '주문번호', cell: (p) => p.orderNo },
          { head: '금액', num: true, cell: (p) => formatAmount(p.amount) },
          { head: '수수료', num: true, cell: (p) => formatAmount(p.feeAmount) },
          { head: '환불(예약 포함)', num: true, cell: (p) => formatAmount(p.refundReserved) },
          { head: '상태', cell: (p) => <Status labels={PAYMENT_STATUS} code={p.status} /> },
          { head: '생성(KST)', cell: (p) => formatTime(p.createdAt) },
          { head: '승인(KST)', cell: (p) => formatTime(p.approvedAt) },
        ]}
      />
    </>
  )
}
