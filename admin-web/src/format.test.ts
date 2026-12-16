import { describe, expect, it } from 'vitest'
import { formatAmount, formatTime, kstToInstant, kstYesterday, parseAmount } from './format'

describe('금액', () => {
  it('최소 단위를 소수 자릿수만큼 옮겨 표시하고 정밀도를 잃지 않는다', () => {
    expect(formatAmount('1234500000', 6)).toBe('1,234.5')
    expect(formatAmount('1', 6)).toBe('0.000001')
    expect(formatAmount('0', 6)).toBe('0')
    expect(formatAmount('-2500000', 6)).toBe('-2.5')
    expect(formatAmount('1000', 0)).toBe('1,000')
    expect(formatAmount('12345678901234567890123456789012345678', 18)).toBe('12,345,678,901,234,567,890.123456789012345678')
  })

  it('입력한 금액을 최소 단위 문자열로 바꾸고, 표시한 값을 다시 넣으면 같은 값이 된다', () => {
    expect(parseAmount('1,234.5', 6)).toBe('1234500000')
    expect(parseAmount(' 0.000001 ', 6)).toBe('1')
    expect(parseAmount('5', 0)).toBe('5')
    const big = '12345678901234567890123456789012345678'
    expect(parseAmount(formatAmount(big, 18), 18)).toBe(big)
  })

  it.each(['', '0', '0.0', '-1', '1e3', '1,23', '.5', '1.', 'abc', '1.0000001'])('"%s"은 받지 않는다', (input) => {
    expect(() => parseAmount(input, 6)).toThrow()
  })
})

describe('시각', () => {
  it('UTC를 한국 시간으로 보이고, 한국 시간 입력을 UTC로 보낸다', () => {
    expect(formatTime('2026-12-15T15:00:00Z')).toBe('2026-12-16 00:00:00')
    expect(kstToInstant('2026-12-16T00:00')).toBe('2026-12-15T15:00:00.000Z')
  })

  it('어제는 한국 날짜 기준이다', () => {
    expect(kstYesterday(Date.parse('2026-12-15T15:30:00Z'))).toBe('2026-12-15')
    expect(kstYesterday(Date.parse('2026-12-15T14:30:00Z'))).toBe('2026-12-14')
  })
})
