import { type FormEvent, useState } from 'react'
import { Navigate, NavLink, Route, Routes } from 'react-router-dom'
import { api, sessionStore } from './api'
import { label, ROLE } from './labels'
import { Approvals } from './pages/Approvals'
import { Batches } from './pages/Batches'
import { Dashboard } from './pages/Dashboard'
import { Dlq } from './pages/Dlq'
import { Merchants } from './pages/Merchants'
import { Mismatches } from './pages/Mismatches'
import { PaymentDetailPage } from './pages/PaymentDetail'
import { Payments } from './pages/Payments'
import { SettlementDetailPage } from './pages/SettlementDetail'
import { Settlements } from './pages/Settlements'
import { Withdrawals } from './pages/Withdrawals'
import { ErrorBox, text, useSession } from './ui'

const MENU = [
  ['/payments', '결제'], ['/approvals', '승인 대기'], ['/mismatches', '불일치'],
  ['/settlements', '정산'], ['/batches', '배치'], ['/merchants', '가맹점'],
  ['/withdrawals', '출금 확인'], ['/dlq', 'DLQ'], ['/dashboard', '대시보드'],
] as const

export function App() {
  const session = useSession()
  if (!session) return <Login />
  return (
    <>
      <header>
        <strong>StablePG 백오피스</strong>
        <nav>{MENU.map(([to, name]) => <NavLink key={to} to={to}>{name}</NavLink>)}</nav>
        <span>{session.loginId} ({label(ROLE, session.role)})</span>
        <button type="button" onClick={() => sessionStore.set(null)}>로그아웃</button>
      </header>
      <main>
        <Routes>
          <Route path="/payments" element={<Payments />} />
          <Route path="/payments/:paymentKey" element={<PaymentDetailPage />} />
          <Route path="/approvals" element={<Approvals />} />
          <Route path="/mismatches" element={<Mismatches />} />
          <Route path="/settlements" element={<Settlements />} />
          <Route path="/settlements/:id" element={<SettlementDetailPage />} />
          <Route path="/batches" element={<Batches />} />
          <Route path="/merchants" element={<Merchants />} />
          <Route path="/withdrawals" element={<Withdrawals />} />
          <Route path="/dlq" element={<Dlq />} />
          <Route path="/dashboard" element={<Dashboard />} />
          <Route path="*" element={<Navigate to="/payments" replace />} />
        </Routes>
      </main>
    </>
  )
}

function Login() {
  const [error, setError] = useState<unknown>()
  const [pending, setPending] = useState(false)
  const submit = async (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault()
    const form = new FormData(e.currentTarget)
    setPending(true)
    try {
      const r = await api<{ accessToken: string; adminId: number; loginId: string; role: string }>(
        'POST', '/auth/login', { loginId: text(form, 'loginId'), password: String(form.get('password')) },
      )
      sessionStore.set({ token: r.accessToken, adminId: r.adminId, loginId: r.loginId, role: r.role })
    } catch (err) {
      setError(err)
      setPending(false)
    }
  }
  return (
    <form className="login" onSubmit={submit}>
      <h1>StablePG 백오피스</h1>
      <label>로그인 아이디<input name="loginId" autoComplete="username" required /></label>
      <label>비밀번호<input name="password" type="password" autoComplete="current-password" required /></label>
      <button type="submit" disabled={pending}>로그인</button>
      <ErrorBox error={error} />
    </form>
  )
}
