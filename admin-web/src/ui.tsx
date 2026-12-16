import { type FormEvent, type ReactNode, useCallback, useEffect, useRef, useState, useSyncExternalStore } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { api, ApiError, type Page, query, sessionStore } from './api'
import type { Labels } from './labels'
import { label } from './labels'

export const useSession = () => useSyncExternalStore(sessionStore.subscribe, sessionStore.get)

/** 승인자 전용 기능을 쓸 수 없는 이유. 쓸 수 있으면 undefined. */
export function useApproverOnly(): string | undefined {
  return useSession()?.role === 'APPROVER' ? undefined : '승인자 권한이 필요합니다.'
}

/** GET 조회. 경로가 바뀌거나 reload하면 다시 읽고, 늦게 도착한 이전 응답은 버린다. */
export function useLoad<T>(path: string | null) {
  const [state, setState] = useState<{ path: string | null; data?: T; error?: unknown }>({ path: null })
  const [version, setVersion] = useState(0)
  useEffect(() => {
    if (path === null) return
    let current = true
    api<T>('GET', path).then(
      (data) => { if (current) setState({ path, data }) },
      (error: unknown) => { if (current) setState({ path, error }) },
    )
    return () => { current = false }
  }, [path, version])
  const reload = useCallback(() => setVersion((v) => v + 1), [])
  return state.path === path ? { data: state.data, error: state.error, reload } : { data: undefined, error: undefined, reload }
}

export function ErrorBox({ error }: { error: unknown }) {
  if (!error) return null
  return (
    <p role="alert" className="error">
      {error instanceof Error ? error.message : String(error)}
      {error instanceof ApiError && error.traceId && <small> 추적 ID: {error.traceId}</small>}
    </p>
  )
}

export interface Column<T> { head: string; cell: (row: T) => ReactNode; num?: boolean }

export function Table<T>({ rows, columns, rowKey, empty = '내역이 없습니다.' }: {
  rows: T[]; columns: Column<T>[]; rowKey: (row: T, index: number) => string | number; empty?: string
}) {
  return (
    <div className="scroll">
      <table>
        <thead><tr>{columns.map((c) => <th key={c.head} className={c.num ? 'num' : undefined}>{c.head}</th>)}</tr></thead>
        <tbody>
          {rows.map((row, i) => (
            <tr key={rowKey(row, i)}>{columns.map((c) => <td key={c.head} className={c.num ? 'num' : undefined}>{c.cell(row)}</td>)}</tr>
          ))}
          {rows.length === 0 && <tr><td colSpan={columns.length}>{empty}</td></tr>}
        </tbody>
      </table>
    </div>
  )
}

/** 커서 목록. 조건(params)이 바뀌면 첫 페이지부터 다시 읽는다. columns에 준 reload는 지금 페이지를 다시 읽는다. */
export function PagedTable<T>(props: {
  path: string; params?: Record<string, string | null | undefined>
  columns: (reload: () => void) => Column<T>[]; rowKey: (row: T) => string | number
}) {
  return <Pages key={props.path + query(props.params ?? {})} {...props} />
}

function Pages<T>({ path, params, columns, rowKey }: Parameters<typeof PagedTable<T>>[0]) {
  const [cursors, setCursors] = useState<string[]>([])
  const { data, error, reload } = useLoad<Page<T>>(path + query({ ...params, cursor: cursors.at(-1) }))
  return (
    <>
      <ErrorBox error={error} />
      {!data && !error && <p>불러오는 중…</p>}
      {data && <Table rows={data.items} columns={columns(reload)} rowKey={rowKey} empty="조건에 맞는 항목이 없습니다." />}
      <div className="pager">
        <button type="button" disabled={cursors.length === 0} onClick={() => setCursors(cursors.slice(0, -1))}>이전</button>
        <span>{cursors.length + 1}쪽</span>
        <button type="button" disabled={!data?.nextCursor} onClick={() => setCursors([...cursors, data!.nextCursor!])}>다음</button>
        <button type="button" onClick={reload}>새로고침</button>
      </div>
    </>
  )
}

/** 조회 조건. 값은 주소창의 쿼리에 두어 새로고침하거나 뒤로 가도 유지된다. */
export function Filters({ children }: { children: (value: (name: string) => string) => ReactNode }) {
  const [params, setParams] = useSearchParams()
  const submit = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault()
    const next = new URLSearchParams()
    new FormData(e.currentTarget).forEach((v, k) => { if (typeof v === 'string' && v.trim()) next.append(k, v.trim()) })
    setParams(next)
  }
  return (
    <form className="filters" key={params.toString()} onSubmit={submit}>
      {children((name) => params.get(name) ?? '')}
      <button type="submit">검색</button>
      <button type="button" onClick={() => setParams({})}>초기화</button>
    </form>
  )
}

export function Select({ name, text, labels, value, all = '전체' }: { name: string; text: string; labels: Labels; value?: string; all?: string | null }) {
  return (
    <label>{text}
      <select name={name} defaultValue={value}>
        {all !== null && <option value="">{all}</option>}
        {Object.entries(labels).map(([code, l]) => <option key={code} value={code}>{l}</option>)}
      </select>
    </label>
  )
}

export function Status({ labels, code }: { labels: Labels; code: string }) {
  return <span title={code}>{label(labels, code)}</span>
}

/** 결제 상세로 가는 링크. 이어진 결제가 없으면 '-'. */
export function PaymentLink({ paymentKey }: { paymentKey: string | null }) {
  return paymentKey ? <Link to={`/payments/${paymentKey}`}>{paymentKey}</Link> : '-'
}

export function Fields({ items }: { items: [string, ReactNode][] }) {
  return <dl>{items.map(([k, v]) => <div key={k}><dt>{k}</dt><dd>{v}</dd></div>)}</dl>
}

/**
 * 변경 작업 버튼. 할 수 없으면 숨기지 않고 비활성화한 채 이유를 보여 준다.
 * 누르면 대화상자를 열고, 입력(fields)이 있으면 입력한 내용을 confirm으로 보여 준 뒤 한 번 더 확인받아 실행한다.
 */
export function Action({ text, disabledReason, title = text, fields, confirm, run, onDone }: {
  text: string
  disabledReason?: string
  title?: string
  fields?: ReactNode
  /** 실행 전에 보여 줄 내용. 입력이 잘못됐으면 Error를 던진다. */
  confirm: (form: FormData) => ReactNode
  /** 실행하고 결과 문구를 돌려준다. requestKey는 대화상자를 여는 동안 같아 멱등키로 쓴다. */
  run: (form: FormData, requestKey: string) => Promise<ReactNode>
  onDone: () => void
}) {
  const [open, setOpen] = useState(false)
  return (
    <span className="action">
      <button type="button" disabled={!!disabledReason} title={disabledReason} onClick={() => setOpen(true)}>{text}</button>
      {disabledReason && <small>{disabledReason}</small>}
      {open && (
        <ActionDialog title={title} fields={fields} confirm={confirm} run={run} onClose={(changed) => {
          setOpen(false)
          if (changed) onDone()
        }} />
      )}
    </span>
  )
}

function ActionDialog({ title, fields, confirm, run, onClose }: {
  title: string; fields?: ReactNode; confirm: (form: FormData) => ReactNode
  run: (form: FormData, requestKey: string) => Promise<ReactNode>; onClose: (attempted: boolean) => void
}) {
  const ref = useRef<HTMLDialogElement>(null)
  const [requestKey] = useState(() => Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => b.toString(16).padStart(2, '0')).join(''))
  const [review, setReview] = useState<{ form: FormData; body: ReactNode } | null>(() =>
    fields ? null : { form: new FormData(), body: confirm(new FormData()) })
  const [error, setError] = useState<unknown>()
  const [result, setResult] = useState<ReactNode>()
  const [pending, setPending] = useState(false)
  const attempted = useRef(false)

  useEffect(() => { ref.current?.showModal() }, [])

  const toReview = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault()
    const form = new FormData(e.currentTarget)
    try {
      setReview({ form, body: confirm(form) })
      setError(undefined)
    } catch (err) {
      setError(err)
    }
  }
  const execute = async () => {
    setPending(true)
    setError(undefined)
    attempted.current = true
    try {
      setResult(await run(review!.form, requestKey))
    } catch (err) {
      setError(err)
    } finally {
      setPending(false)
    }
  }
  const close = () => onClose(attempted.current)

  return (
    <dialog ref={ref} aria-label={title} onCancel={(e) => { e.preventDefault(); if (!pending) close() }}>
      <h2>{title}</h2>
      {fields && (
        <form onSubmit={toReview} hidden={!!review}>
          {fields}
          <div className="buttons"><button type="submit">다음</button><button type="button" onClick={close}>취소</button></div>
        </form>
      )}
      {review && result === undefined && (
        <>
          <div>{review.body}</div>
          <div className="buttons">
            <button type="button" disabled={pending} onClick={execute}>{pending ? '처리 중…' : '실행'}</button>
            {fields && <button type="button" disabled={pending} onClick={() => { setReview(null); setError(undefined) }}>수정</button>}
            <button type="button" disabled={pending} onClick={close}>취소</button>
          </div>
        </>
      )}
      {result !== undefined && <><div role="status">{result}</div><div className="buttons"><button type="button" onClick={close}>닫기</button></div></>}
      <ErrorBox error={error} />
    </dialog>
  )
}

export const text = (form: FormData, name: string): string => String(form.get(name) ?? '').trim()

export function address(form: FormData, name: string): string {
  const value = text(form, name)
  if (!/^0x[0-9a-fA-F]{40}$/.test(value)) throw new Error('주소는 0x로 시작하는 40자리 16진수여야 합니다.')
  return value
}
