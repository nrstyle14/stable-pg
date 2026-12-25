import { useState } from 'react'
import { api, type StuckWithdrawal } from '../api'
import { formatAmount, formatTime } from '../format'
import { label, WITHDRAWAL_SOURCE, WITHDRAWAL_STATUS } from '../labels'
import { Action, PagedTable, Status } from '../ui'

export function Withdrawals() {
  // 재전송한 출금은 목록에서 빠지므로 첫 페이지부터 다시 읽는다.
  const [done, setDone] = useState(0)
  return (
    <>
      <h1>출금 확인</h1>
      <p>오래 확정되지 않은 출금입니다. 출금은 nonce 순서대로 처리되므로, 여러 건이 막혀 있으면 nonce가 가장 작은 건부터 재전송하세요.</p>
      <PagedTable<StuckWithdrawal>
        key={done} path="/withdrawals" rowKey={(w) => w.id}
        columns={() => [
          { head: '출금', cell: (w) => w.id },
          { head: '원천', cell: (w) => <><Status labels={WITHDRAWAL_SOURCE} code={w.sourceType} /> {w.sourceId}</> },
          { head: '금액', num: true, cell: (w) => formatAmount(w.amount) },
          { head: '받는 주소', cell: (w) => <code>{w.toAddress}</code> },
          { head: 'nonce', num: true, cell: (w) => w.nonce ?? '-' },
          { head: '트랜잭션 해시', cell: (w) => w.txHash ? <code>{w.txHash}</code> : '-' },
          { head: '상태', cell: (w) => <Status labels={WITHDRAWAL_STATUS} code={w.status} /> },
          { head: '전송 시도', num: true, cell: (w) => w.attempt },
          { head: '재전송', num: true, cell: (w) => w.resendCount },
          { head: '요청(KST)', cell: (w) => formatTime(w.createdAt) },
          { head: '마지막 변경(KST)', cell: (w) => formatTime(w.updatedAt) },
          {
            head: '처리', cell: (w) => (
              <Action
                text="수수료 올려 재전송" title={`출금 ${w.id} 재전송`} onDone={() => setDone(done + 1)}
                disabledReason={w.resendable ? undefined : '아직 서명하지 않은 출금입니다. 수탁 지갑 잔액을 확인하세요.'}
                confirm={() => (
                  <p>
                    {label(WITHDRAWAL_SOURCE, w.sourceType)} {w.sourceId}의 출금 {formatAmount(w.amount)}을(를) 같은 nonce({w.nonce})로 수수료를 올려 다시 보냅니다.
                    수수료는 이전보다 12.5% 이상 오릅니다. 같은 nonce라 두 번 출금되지 않습니다.
                  </p>
                )}
                run={async () => {
                  const r = await api<{ txHash: string }>('POST', `/withdrawals/${w.id}/resend`)
                  return <>다시 서명했습니다. 출금 워커가 곧 전송합니다. 새 해시: <code>{r.txHash}</code></>
                }}
              />
            ),
          },
        ]}
      />
    </>
  )
}
