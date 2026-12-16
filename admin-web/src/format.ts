declare const __TOKEN_DECIMALS__: number

export const TOKEN_DECIMALS = __TOKEN_DECIMALS__

/** 최소 단위 정수 문자열을 토큰 단위로 표시한다. 부동소수점을 거치지 않는다. 예: 소수 6자리에서 "1234500000" → "1,234.5" */
export function formatAmount(minor: string, decimals = TOKEN_DECIMALS): string {
  const value = BigInt(minor)
  const digits = (value < 0n ? -value : value).toString().padStart(decimals + 1, '0')
  const whole = digits.slice(0, digits.length - decimals).replace(/\B(?=(\d{3})+$)/g, ',')
  const fraction = digits.slice(digits.length - decimals).replace(/0+$/, '')
  return (value < 0n ? '-' : '') + whole + (fraction ? `.${fraction}` : '')
}

/** 입력한 토큰 단위 금액을 서버로 보낼 최소 단위 문자열로 바꾼다. 반올림하지 않고, 표현할 수 없는 값은 거절한다. */
export function parseAmount(input: string, decimals = TOKEN_DECIMALS): string {
  const text = input.trim()
  if (!/^(\d+|\d{1,3}(,\d{3})+)(\.\d+)?$/.test(text)) throw new Error('금액은 0보다 큰 숫자로 입력하세요.')
  const [whole = '', fraction = ''] = text.replaceAll(',', '').split('.')
  if (fraction.length > decimals) throw new Error(`소수점 아래는 ${decimals}자리까지 입력할 수 있습니다.`)
  const value = BigInt(whole + fraction.padEnd(decimals, '0'))
  if (value <= 0n) throw new Error('금액은 0보다 커야 합니다.')
  return value.toString()
}

const KST = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Seoul', dateStyle: 'short', timeStyle: 'medium' })

/** UTC 순간을 한국 시간으로 표시한다. */
export const formatTime = (instant: string | null): string => (instant ? KST.format(new Date(instant)) : '-')

/** datetime-local 입력(한국 시간)을 서버가 받는 UTC 순간으로 바꾼다. */
export const kstToInstant = (local: string): string => new Date(`${local}${local.length === 16 ? ':00' : ''}+09:00`).toISOString()

/** 한국 날짜 기준 어제(yyyy-MM-dd). 기준일 Job은 오늘을 받지 않는다. */
export const kstYesterday = (now = Date.now()): string => KST.format(new Date(now - 86_400_000)).slice(0, 10)

export const formatBps = (bps: number): string => `${(bps / 100).toFixed(2)}%`
