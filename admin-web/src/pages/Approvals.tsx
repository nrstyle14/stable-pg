import { api, type Approval } from '../api'
import { formatAmount, formatTime } from '../format'
import { APPROVAL_ACTION, APPROVAL_STATUS, label } from '../labels'
import { Action, Fields, PagedTable, Status, useApproverOnly, useSession } from '../ui'

const PAYLOAD: Record<string, string> = {
  refundKey: '환불', paymentKey: '결제', merchantId: '가맹점', amount: '금액', feeRefund: '환급 수수료', toAddress: '받는 주소', reason: '사유',
  requestedBy: '요청자', control: '통제 기준', settleDate: '기준일', payoutAmount: '지급액', settlementAddress: '새 지갑', previousAddress: '현재 지갑',
}
const AMOUNTS = ['amount', 'feeRefund', 'payoutAmount']

function Payload({ payload }: { payload: Approval['payload'] }) {
  return <Fields items={Object.entries(payload).map(([k, v]) =>
    [PAYLOAD[k] ?? k, v === null ? '-' : AMOUNTS.includes(k) ? formatAmount(String(v)) : String(v)])} />
}

function Decision({ approval, kind, disabledReason, onDone }: { approval?: Approval; kind: 'approve' | 'reject'; disabledReason?: string; onDone: () => void }) {
  const name = kind === 'approve' ? '승인' : '반려'
  return (
    <Action
      text={name} disabledReason={disabledReason} title={approval ? `${label(APPROVAL_ACTION, approval.actionType)} ${name}` : name} onDone={onDone}
      confirm={() => <>{approval && <Payload payload={approval.payload} />}<p>{name}하면 되돌릴 수 없습니다.</p></>}
      run={async () => { await api('POST', `/approvals/${approval!.id}/${kind}`); return `${name}했습니다.` }}
    />
  )
}

/** 본인이 올린 요청과 결과. 승인자가 아니어도 본다. */
function MyRequests() {
  return (
    <>
      <h2>내가 올린 요청</h2>
      <PagedTable<Approval>
        path="/approvals/mine" rowKey={(a) => a.id}
        columns={() => [
          { head: '번호', cell: (a) => a.id },
          { head: '작업', cell: (a) => <Status labels={APPROVAL_ACTION} code={a.actionType} /> },
          { head: '내용', cell: (a) => <Payload payload={a.payload} /> },
          { head: '상태', cell: (a) => <Status labels={APPROVAL_STATUS} code={a.status} /> },
          { head: '요청(KST)', cell: (a) => formatTime(a.createdAt) },
          { head: '처리자', cell: (a) => a.decidedBy === null ? '-' : `ADMIN:${a.decidedBy}` },
          { head: '처리(KST)', cell: (a) => formatTime(a.decidedAt) },
        ]}
      />
    </>
  )
}

export function Approvals() {
  const session = useSession()
  const blocked = useApproverOnly()
  if (blocked) {
    return (
      <>
        <h1>승인 대기</h1>
        <p>승인 대기 목록은 승인자만 볼 수 있습니다. 본인이 올린 요청의 결과는 아래에서 확인하세요.</p>
        {(['approve', 'reject'] as const).map((kind) => <Decision key={kind} kind={kind} disabledReason={blocked} onDone={() => {}} />)}
        <MyRequests />
      </>
    )
  }
  return (
    <>
      <h1>승인 대기</h1>
      <PagedTable<Approval>
        path="/approvals" rowKey={(a) => a.id}
        columns={(reload) => [
          { head: '번호', cell: (a) => a.id },
          { head: '작업', cell: (a) => <Status labels={APPROVAL_ACTION} code={a.actionType} /> },
          { head: '내용', cell: (a) => <Payload payload={a.payload} /> },
          { head: '요청자', cell: (a) => a.requestedBy === 0 ? '가맹점' : `ADMIN:${a.requestedBy}` },
          { head: '요청(KST)', cell: (a) => formatTime(a.createdAt) },
          {
            head: '처리', cell: (a) => {
              const own = a.requestedBy === session?.adminId ? '본인이 요청한 건은 처리할 수 없습니다.' : undefined
              return <><Decision approval={a} kind="approve" disabledReason={own} onDone={reload} /><Decision approval={a} kind="reject" disabledReason={own} onDone={reload} /></>
            },
          },
        ]}
      />
      <MyRequests />
    </>
  )
}
