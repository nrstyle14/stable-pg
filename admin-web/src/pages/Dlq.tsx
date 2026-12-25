import { useState } from 'react'
import { api, type DeadLetter } from '../api'
import { formatTime } from '../format'
import { Action, PagedTable } from '../ui'

export function Dlq() {
  // 재처리한 이벤트는 목록에서 빠지므로 첫 페이지부터 다시 읽는다.
  const [done, setDone] = useState(0)
  return (
    <>
      <h1>DLQ</h1>
      <p>재시도 한도를 넘겨 처리하지 못한 이벤트입니다. 원인을 고친 뒤 재처리하세요.</p>
      <PagedTable<DeadLetter>
        key={done} path="/dlq" rowKey={(d) => d.position}
        columns={() => [
          { head: '실패(KST)', cell: (d) => formatTime(d.failedAt) },
          { head: '이벤트', cell: (d) => <>{d.type ?? '-'}<br /><code>{d.eventId ?? '-'}</code></> },
          { head: '토픽', cell: (d) => d.topic },
          { head: '키', cell: (d) => <code>{d.aggregateKey ?? '-'}</code> },
          { head: '컨슈머 그룹', cell: (d) => d.consumerGroup ?? '-' },
          { head: '오류', cell: (d) => <code>{d.error ?? '-'}</code> },
          { head: '본문', cell: (d) => <details><summary>보기</summary><code>{d.body}</code></details> },
          {
            head: '처리', cell: (d) => (
              <Action
                text="재처리" title="DLQ 이벤트 재처리" onDone={() => setDone(done + 1)}
                disabledReason={d.eventId ? undefined : '본문을 읽을 수 없어 재처리할 수 없습니다.'}
                confirm={() => <p>{d.type} 이벤트({d.eventId})를 {d.topic} 토픽으로 다시 발행합니다. 이미 처리한 컨슈머는 건너뜁니다.</p>}
                run={async () => {
                  await api('POST', `/dlq/${d.eventId}/reprocess`)
                  return '다시 발행했습니다. 처리에 성공하면 목록에서 빠집니다. 남아 있으면 잠시 뒤 새로고침하세요. 다시 실패하면 목록에 남습니다.'
                }}
              />
            ),
          },
        ]}
      />
    </>
  )
}
