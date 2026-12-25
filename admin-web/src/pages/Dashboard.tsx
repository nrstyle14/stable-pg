import { Link } from 'react-router-dom'
import type { DashboardSummary } from '../api'
import { formatAmount } from '../format'
import { label, MISMATCH_TYPE } from '../labels'
import { ErrorBox, Fields, Table, useLoad } from '../ui'

export function Dashboard() {
  const { data, error, reload } = useLoad<DashboardSummary>('/dashboard/summary')
  const today = data?.days[0]
  const mismatches = data?.unresolvedMismatches.reduce((sum, m) => sum + m.count, 0) ?? 0
  return (
    <>
      <h1>대시보드</h1>
      <ErrorBox error={error} />
      {!data && !error && <p>불러오는 중…</p>}
      {data && today && (
        <>
          <Fields items={[
            ['오늘 거래액', `${formatAmount(today.approvedAmount)} (${today.approvedCount}건)`],
            ['미해결 불일치', <Link to="/mismatches">{mismatches}건</Link>],
            ['정산 대기 금액', `${formatAmount(data.pendingSettlementAmount)} (${data.pendingSettlementCount}건)`],
            ['체인 지연', data.chainLagBlocks === null ? '아직 모름' : `${data.chainLagBlocks}블록`],
            ['마지막 스캔', data.secondsSinceScan === null ? '아직 모름' : `${data.secondsSinceScan}초 전`],
          ]} />
          <h2>일별 거래액(KST)</h2>
          <Table
            rows={data.days} rowKey={(d) => d.date}
            columns={[
              { head: '날짜', cell: (d) => d.date },
              { head: '승인 건수', num: true, cell: (d) => d.approvedCount },
              { head: '승인 금액', num: true, cell: (d) => formatAmount(d.approvedAmount) },
              { head: '환불 건수', num: true, cell: (d) => d.refundedCount },
              { head: '환불 금액', num: true, cell: (d) => formatAmount(d.refundedAmount) },
            ]}
          />
          <h2>미해결 불일치 유형</h2>
          <Table
            rows={data.unresolvedMismatches} rowKey={(m) => m.type} empty="미해결 불일치가 없습니다."
            columns={[
              { head: '유형', cell: (m) => <Link to={`/mismatches?type=${m.type}`}>{label(MISMATCH_TYPE, m.type)}</Link> },
              { head: '건수', num: true, cell: (m) => m.count },
            ]}
          />
        </>
      )}
      <div className="pager"><button type="button" onClick={reload}>새로고침</button></div>
    </>
  )
}
