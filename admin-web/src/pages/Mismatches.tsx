import { useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { api, type Mismatch } from '../api'
import { formatAmount, formatTime } from '../format'
import { ALLOWED_RESOLUTIONS, label, MISMATCH_STATUS, MISMATCH_TYPE, RESOLUTION } from '../labels'
import { Action, address, Fields, Filters, PagedTable, PaymentLink, Select, Status, text, useSession } from '../ui'

function ResolveFields({ type }: { type: string }) {
  const allowed = ALLOWED_RESOLUTIONS[type] ?? ['NO_ACTION']
  const [resolution, setResolution] = useState(allowed[0])
  return (
    <>
      <label>조치
        <select name="resolutionType" value={resolution} onChange={(e) => setResolution(e.target.value)}>
          {allowed.map((r) => <option key={r} value={r}>{label(RESOLUTION, r)}</option>)}
        </select>
      </label>
      {resolution === 'REFUND' && <label>환불 받을 주소<input name="refundAddress" required /></label>}
      <label>사유<textarea name="note" maxLength={500} required /></label>
    </>
  )
}

export function Mismatches() {
  const [params] = useSearchParams()
  const me = `ADMIN:${useSession()?.adminId}`
  return (
    <>
      <h1>불일치</h1>
      <Filters>
        {(value) => (
          <>
            <Select name="type" text="유형" labels={MISMATCH_TYPE} value={value('type')} />
            <Select name="status" text="상태" labels={MISMATCH_STATUS} value={value('status')} all="해결되지 않은 건" />
            <label>가맹점 ID<input name="merchantId" inputMode="numeric" pattern="\d+" defaultValue={value('merchantId')} /></label>
          </>
        )}
      </Filters>
      <PagedTable<Mismatch>
        path="/mismatches" params={{ type: params.get('type'), status: params.get('status'), merchantId: params.get('merchantId') }}
        rowKey={(m) => m.id}
        columns={(reload) => [
          { head: '번호', cell: (m) => m.id },
          { head: '유형', cell: (m) => <Status labels={MISMATCH_TYPE} code={m.type} /> },
          { head: '상태', cell: (m) => <Status labels={MISMATCH_STATUS} code={m.status} /> },
          { head: '차이 금액', num: true, cell: (m) => formatAmount(m.diffAmount) },
          { head: '가맹점', cell: (m) => m.merchantId ?? '-' },
          { head: '결제', cell: (m) => <PaymentLink paymentKey={m.paymentKey} /> },
          { head: '담당자', cell: (m) => m.assignee ?? '-' },
          { head: '조치', cell: (m) => m.resolutionType ? <>{label(RESOLUTION, m.resolutionType)}: {m.resolutionNote}</> : '-' },
          { head: '등록(KST)', cell: (m) => formatTime(m.createdAt) },
          { head: '해결(KST)', cell: (m) => formatTime(m.resolvedAt) },
          {
            head: '처리', cell: (m) => {
              const refunding = m.status === 'INVESTIGATING' && m.resolutionType === 'REFUND'
              return (
                <>
                  <Action
                    text="담당자 지정" disabledReason={m.status === 'RESOLVED' ? '이미 해결된 건입니다.' : undefined} onDone={reload}
                    fields={<label>담당자<input name="assignee" maxLength={50} defaultValue={m.assignee ?? me} required /></label>}
                    confirm={(f) => <p>불일치 {m.id}의 담당자를 {text(f, 'assignee')}(으)로 지정하고 조사 중으로 둡니다.</p>}
                    run={async (f) => { await api('POST', `/mismatches/${m.id}/assign`, { assignee: text(f, 'assignee') }); return '담당자를 지정했습니다.' }}
                  />
                  <Action
                    text="해결" title={`불일치 ${m.id} 해결`} onDone={reload}
                    disabledReason={
                      m.status === 'RESOLVED' ? '이미 해결된 건입니다.'
                        : m.status === 'OPEN' ? '담당자를 먼저 지정하세요.'
                          : refunding ? '환불을 전송 중입니다. 전송이 확정되면 해결됩니다.' : undefined
                    }
                    fields={<ResolveFields type={m.type} />}
                    confirm={(f) => {
                      if (!text(f, 'note')) throw new Error('사유를 입력하세요.')
                      const refund = text(f, 'resolutionType') === 'REFUND'
                      return <>
                        <Fields items={[
                          ['유형', label(MISMATCH_TYPE, m.type)], ['차이 금액', formatAmount(m.diffAmount)],
                          ['조치', label(RESOLUTION, text(f, 'resolutionType'))], ['사유', text(f, 'note')],
                          ...(refund ? [['환불 받을 주소', <code>{address(f, 'refundAddress')}</code>] as [string, React.ReactNode]] : []),
                        ]} />
                        <p>해결 처리는 되돌릴 수 없습니다.</p>
                      </>
                    }}
                    run={async (f) => {
                      const r = await api<Mismatch>('POST', `/mismatches/${m.id}/resolve`, {
                        resolutionType: text(f, 'resolutionType'), note: text(f, 'note'), refundAddress: text(f, 'refundAddress') || null,
                      })
                      return r.status === 'RESOLVED' ? '해결 처리했습니다.' : '환불 전송을 요청했습니다. 전송이 확정되면 해결됩니다.'
                    }}
                  />
                </>
              )
            },
          },
        ]}
      />
    </>
  )
}
