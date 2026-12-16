import { api, type Merchant } from '../api'
import { formatBps } from '../format'
import { Action, address, Fields, PagedTable, text } from '../ui'

function bps(form: FormData): number {
  const value = text(form, 'feeRateBps')
  if (!/^\d+$/.test(value) || Number(value) > 10_000) throw new Error('수수료율은 0~10000 bps의 정수여야 합니다.')
  return Number(value)
}

/** 바뀐 항목만 보낸다. 빈 웹훅 주소는 지운다는 뜻이다. */
function changes(m: Merchant, form: FormData): { feeRateBps?: number; webhookUrl?: string } {
  const fee = bps(form)
  const webhook = text(form, 'webhookUrl')
  const body = { ...(fee !== m.feeRateBps && { feeRateBps: fee }), ...(webhook !== (m.webhookUrl ?? '') && { webhookUrl: webhook }) }
  if (Object.keys(body).length === 0) throw new Error('바뀐 내용이 없습니다.')
  return body
}

export function Merchants() {
  return (
    <>
      <h1>가맹점</h1>
      <PagedTable<Merchant>
        path="/merchants" rowKey={(m) => m.id}
        columns={(reload) => [
          { head: '번호', cell: (m) => m.id },
          { head: '이름', cell: (m) => m.name },
          { head: '수수료율', num: true, cell: (m) => formatBps(m.feeRateBps) },
          { head: '정산 지갑', cell: (m) => <code>{m.settlementAddress}</code> },
          { head: '웹훅 주소', cell: (m) => m.webhookUrl ?? '-' },
          { head: 'API 키', cell: (m) => <code>{m.apiKeyPrefix}…</code> },
          { head: '정산 보류', cell: (m) => m.settlementHold ? '보류 중' : '-' },
          {
            head: '처리', cell: (m) => (
              <>
                <Action
                  text="수정" title={`${m.name} 수정`} onDone={reload}
                  fields={<>
                    <label>수수료율(bps, 100 = 1%)<input name="feeRateBps" inputMode="numeric" defaultValue={m.feeRateBps} required /></label>
                    <label>웹훅 주소<input name="webhookUrl" maxLength={500} defaultValue={m.webhookUrl ?? ''} /></label>
                  </>}
                  confirm={(f) => {
                    const c = changes(m, f)
                    return <Fields items={[
                      ...(c.feeRateBps !== undefined ? [['수수료율', `${formatBps(m.feeRateBps)} → ${formatBps(c.feeRateBps)}`] as [string, string]] : []),
                      ...(c.webhookUrl !== undefined ? [['웹훅 주소', `${m.webhookUrl ?? '없음'} → ${c.webhookUrl || '없음'}`] as [string, string]] : []),
                    ]} />
                  }}
                  run={async (f) => { await api('PATCH', `/merchants/${m.id}`, changes(m, f)); return '수정했습니다.' }}
                />
                <Action
                  text="정산 지갑 변경 요청" title={`${m.name} 정산 지갑 변경 요청`} onDone={reload}
                  fields={<label>새 정산 지갑<input name="settlementAddress" required /></label>}
                  confirm={(f) => <>
                    <Fields items={[['현재', <code>{m.settlementAddress}</code>], ['변경', <code>{address(f, 'settlementAddress')}</code>]]} />
                    <p>승인자가 승인하면 이후 확정되는 정산부터 새 지갑으로 지급합니다.</p>
                  </>}
                  run={async (f) => {
                    const r = await api<{ approvalId: number }>('POST', `/merchants/${m.id}/settlement-address`, { settlementAddress: address(f, 'settlementAddress') })
                    return `승인 요청 ${r.approvalId}번을 만들었습니다.`
                  }}
                />
                <Action
                  text="API 키 재발급" title={`${m.name} API 키 재발급`} onDone={reload}
                  confirm={() => <p>지금 키는 바로 쓸 수 없게 되고 되돌릴 수 없습니다. 새 키는 다음 화면에서 한 번만 보입니다.</p>}
                  run={async () => {
                    const r = await api<{ apiKey: string }>('POST', `/merchants/${m.id}/api-keys/rotate`)
                    return <><p>새 API 키입니다. 닫으면 다시 볼 수 없습니다.</p><code>{r.apiKey}</code></>
                  }}
                />
              </>
            ),
          },
        ]}
      />
    </>
  )
}
