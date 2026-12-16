import { useState } from 'react'
import { useParams } from 'react-router-dom'
import { api, query, type SettlementDetail } from '../api'
import { formatAmount } from '../format'
import { label, SETTLEMENT_STATUS } from '../labels'
import { Action, ErrorBox, Fields, PaymentLink, Status, Table, useLoad } from '../ui'

export function SettlementDetailPage() {
  const { id = '' } = useParams()
  return <Detail key={id} id={id} />
}

function Detail({ id }: { id: string }) {
  const path = `/settlements/${encodeURIComponent(id)}`
  const [cursors, setCursors] = useState<string[]>([])
  const { data, error, reload } = useLoad<SettlementDetail>(path + query({ itemCursor: cursors.at(-1) }))
  if (!data) return error ? <ErrorBox error={error} /> : <p>불러오는 중…</p>
  const s = data.settlement
  return (
    <>
      <h1>정산 {s.id}</h1>
      <Fields items={[
        ['상태', <Status labels={SETTLEMENT_STATUS} code={s.status} />],
        ['기준일', s.settleDate],
        ['가맹점', s.merchantId],
        ['승인', formatAmount(s.approvedAmount)],
        ['환불', formatAmount(s.refundedAmount)],
        ['수수료', formatAmount(s.feeAmount)],
        ['이월', formatAmount(s.carryInAmount)],
        ['지급액', formatAmount(s.payoutAmount)],
      ]} />
      <div className="actions">
        <Action
          text="보류" title="정산 보류" onDone={reload}
          confirm={() => <p>가맹점 {s.merchantId}의 정산을 보류합니다. 이미 확정됐거나 지급 중인 정산은 그대로 두고, 이후 확정되는 정산부터 보류됩니다. 해제하려면 승인자의 승인이 필요합니다.</p>}
          run={async () => { await api('POST', `${path}/hold`); return `가맹점 ${s.merchantId}의 이후 정산을 보류합니다.` }}
        />
        <Action
          text="보류 해제 요청" onDone={reload} disabledReason={s.status === 'HELD' ? undefined : '보류 상태의 정산만 해제를 요청할 수 있습니다.'}
          confirm={() => <p>승인자가 승인하면 가맹점 {s.merchantId}의 보류를 풀고, 이 가맹점의 보류된 정산을 모두 지급합니다.</p>}
          run={async () => `승인 요청 ${(await api<{ approvalId: number }>('POST', `${path}/release`)).approvalId}번을 만들었습니다. 승인자가 승인하면 지급합니다.`}
        />
        <Action
          text="지급 재시도" onDone={reload} disabledReason={s.status === 'PAYOUT_FAILED' ? undefined : '지급이 실패한 정산만 다시 보낼 수 있습니다.'}
          confirm={() => <p>가맹점 {s.merchantId}의 정산 지갑으로 {formatAmount(s.payoutAmount)}을(를) 다시 보냅니다. 되돌릴 수 없습니다.</p>}
          run={async () => `지급을 다시 요청했습니다: ${label(SETTLEMENT_STATUS, (await api<{ status: string }>('POST', `${path}/retry-payout`)).status)}`}
        />
      </div>
      <h2>명세</h2>
      <Table rows={data.items.items} rowKey={(i) => i.id} columns={[
        { head: '번호', cell: (i) => i.id },
        { head: '구분', cell: (i) => i.itemType === 'PAYMENT' ? '결제' : '환불' },
        { head: '대상 번호', cell: (i) => i.itemId },
        { head: '결제', cell: (i) => <PaymentLink paymentKey={i.paymentKey} /> },
        { head: '금액', num: true, cell: (i) => formatAmount(i.amount) },
        { head: '수수료', num: true, cell: (i) => formatAmount(i.feeAmount) },
      ]} />
      <div className="pager">
        <button type="button" disabled={cursors.length === 0} onClick={() => setCursors(cursors.slice(0, -1))}>이전</button>
        <span>{cursors.length + 1}쪽</span>
        <button type="button" disabled={!data.items.nextCursor} onClick={() => setCursors([...cursors, data.items.nextCursor!])}>다음</button>
      </div>
    </>
  )
}
