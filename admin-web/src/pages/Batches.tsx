import { useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { api, type BatchExecution, type BatchResult } from '../api'
import { formatTime, kstToInstant, kstYesterday } from '../format'
import { JOBS, label } from '../labels'
import { Action, Filters, PagedTable, Select, Status, text, useApproverOnly } from '../ui'

const result = (r: BatchResult) => `실행 ${r.executionId}: ${r.status} (읽기 ${r.readCount}, 쓰기 ${r.writeCount})`

function RunFields() {
  const [job, setJob] = useState('settlementJob')
  return (
    <>
      <label>Job
        <select name="jobName" value={job} onChange={(e) => setJob(e.target.value)}>
          {Object.entries(JOBS).map(([code, name]) => <option key={code} value={code}>{name}</option>)}
        </select>
      </label>
      {job === 'paymentExpireJob'
        ? <label key="time">기준 시각(KST)<input type="datetime-local" name="base" required /></label>
        : <label key="date">기준일(KST)<input type="date" name="base" max={kstYesterday()} defaultValue={kstYesterday()} required /></label>}
      <label className="check"><input type="checkbox" name="rerun" /> 이미 완료된 기준값도 다시 실행</label>
    </>
  )
}

export function Batches() {
  const [params] = useSearchParams()
  const approverOnly = useApproverOnly()
  // 수동 실행이 끝나면 목록을 처음부터 다시 만든다.
  const [runs, setRuns] = useState(0)
  return (
    <>
      <h1>배치 실행 이력</h1>
      <Filters>{(value) => <Select name="jobName" text="Job" labels={JOBS} value={value('jobName')} />}</Filters>
      <Action
        text="수동 실행" fields={<RunFields />} onDone={() => setRuns(runs + 1)}
        confirm={(f) => <p>{label(JOBS, text(f, 'jobName'))} Job을 기준값 {text(f, 'base')}(으)로 {f.get('rerun') ? '다시 ' : ''}실행합니다. 끝날 때까지 기다립니다.</p>}
        run={async (f) => {
          const base = text(f, 'base')
          return result(await api<BatchResult>('POST', `/batch/jobs/${text(f, 'jobName')}/run`, {
            base: base.includes('T') ? kstToInstant(base) : base, rerun: !!f.get('rerun'),
          }))
        }}
      />
      <PagedTable<BatchExecution>
        key={runs} path="/batch/executions" params={{ jobName: params.get('jobName') }} rowKey={(e) => e.executionId}
        columns={(reload) => [
          { head: '실행', cell: (e) => e.executionId },
          { head: 'Job', cell: (e) => <Status labels={JOBS} code={e.jobName} /> },
          { head: '기준값', cell: (e) => e.base?.includes('T') ? `${formatTime(e.base)} (KST)` : e.base ?? '-' },
          { head: '실행 경로', cell: (e) => e.trigger === 'MANUAL' ? `수동 ${e.requestedBy ?? ''}` : '스케줄' },
          { head: '시작(KST)', cell: (e) => formatTime(e.startTime) },
          { head: '종료(KST)', cell: (e) => formatTime(e.endTime) },
          { head: '읽기', num: true, cell: (e) => e.readCount },
          { head: '쓰기', num: true, cell: (e) => e.writeCount },
          {
            head: '결과', cell: (e) => <>{e.status}{e.exitMessage && <details><summary>오류 내용</summary><code>{e.exitMessage}</code></details>}</>,
          },
          {
            head: '처리', cell: (e) => {
              const running = ['STARTING', 'STARTED', 'STOPPING'].includes(e.status)
              return (
                <>
                  <Action
                    text="재시작" title={`실행 ${e.executionId} 재시작`} onDone={reload}
                    disabledReason={['FAILED', 'STOPPED'].includes(e.status) ? undefined : '실패한 실행만 재시작할 수 있습니다.'}
                    confirm={() => <p>{label(JOBS, e.jobName)} Job을 기준값 {e.base}(으)로 실패한 스텝부터 다시 실행합니다.</p>}
                    run={async () => result(await api<BatchResult>('POST', `/batch/executions/${e.executionId}/restart`))}
                  />
                  <Action
                    text="멈춘 실행 정리" title={`실행 ${e.executionId} 정리`} onDone={reload}
                    disabledReason={running ? approverOnly : '진행 중으로 남은 실행만 정리할 수 있습니다.'}
                    confirm={() => <p>서버가 죽어 진행 중으로 남은 실행을 실패로 끝냅니다. 실제로 실행 중이면 서버가 거부합니다. 되돌릴 수 없습니다.</p>}
                    run={async () => { await api('POST', `/batch/executions/${e.executionId}/abandon`); return '실패로 정리했습니다. 이제 재시작할 수 있습니다.' }}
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
