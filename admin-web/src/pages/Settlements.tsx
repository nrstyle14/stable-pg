import { Link, useSearchParams } from 'react-router-dom'
import type { Settlement } from '../api'
import { formatAmount } from '../format'
import { SETTLEMENT_STATUS } from '../labels'
import { Filters, PagedTable, Select, Status } from '../ui'

export function Settlements() {
  const [params] = useSearchParams()
  return (
    <>
      <h1>정산</h1>
      <Filters>
        {(value) => (
          <>
            <label>기준일<input type="date" name="settleDate" defaultValue={value('settleDate')} /></label>
            <label>가맹점 ID<input name="merchantId" inputMode="numeric" pattern="\d+" defaultValue={value('merchantId')} /></label>
            <Select name="status" text="상태" labels={SETTLEMENT_STATUS} value={value('status')} />
          </>
        )}
      </Filters>
      <PagedTable<Settlement>
        path="/settlements" params={{ settleDate: params.get('settleDate'), merchantId: params.get('merchantId'), status: params.get('status') }}
        rowKey={(s) => s.id}
        columns={() => [
          { head: '정산', cell: (s) => <Link to={`/settlements/${s.id}`}>{s.id}</Link> },
          { head: '기준일', cell: (s) => s.settleDate },
          { head: '가맹점', cell: (s) => s.merchantId },
          { head: '승인', num: true, cell: (s) => formatAmount(s.approvedAmount) },
          { head: '환불', num: true, cell: (s) => formatAmount(s.refundedAmount) },
          { head: '수수료', num: true, cell: (s) => formatAmount(s.feeAmount) },
          { head: '이월', num: true, cell: (s) => formatAmount(s.carryInAmount) },
          { head: '지급액', num: true, cell: (s) => formatAmount(s.payoutAmount) },
          { head: '상태', cell: (s) => <Status labels={SETTLEMENT_STATUS} code={s.status} /> },
        ]}
      />
    </>
  )
}
