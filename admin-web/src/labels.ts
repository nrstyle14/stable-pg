export const PAYMENT_STATUS = {
  REQUESTED: '요청', DETECTED: '입금 감지', APPROVED: '승인', PARTIAL_REFUNDED: '부분 환불', REFUNDED: '전액 환불', CANCELED: '취소', EXPIRED: '만료',
}
export const REFUND_STATUS = {
  REQUESTED: '요청', PENDING_APPROVAL: '승인 대기', SENDING: '전송 중', COMPLETED: '완료', FAILED: '실패', REJECTED: '반려',
}
export const MISMATCH_TYPE = {
  UNDETECTED_DEPOSIT: '미감지 입금', UNDERPAYMENT: '과소 입금', OVERPAYMENT: '과다 입금', DUPLICATE_DEPOSIT: '중복 입금',
  LATE_DEPOSIT: '지연 입금', LOST_TRANSACTION: '소실 트랜잭션', WITHDRAWAL_MISMATCH: '출금 불일치', SETTLEMENT_MISSING: '정산 누락',
}
export const MISMATCH_STATUS = { OPEN: '미해결', INVESTIGATING: '조사 중', RESOLVED: '해결' }
export const RESOLUTION = {
  MANUAL_MATCH: '수동 매칭', REFUND: '환불', REVERSAL: '역분개', ASSIGN_TO_MERCHANT: '가맹점 귀속', NO_ACTION: '조치 없음',
}
export const SETTLEMENT_STATUS = {
  CALCULATED: '계산됨', CONFIRMED: '확정', PAYOUT_REQUESTED: '지급 요청', PAID: '지급 완료', PAYOUT_FAILED: '지급 실패', HELD: '보류', CARRIED_OVER: '이월',
}
export const APPROVAL_ACTION = { REFUND: '환불', SETTLEMENT_RELEASE: '정산 보류 해제', SETTLEMENT_ADDRESS_CHANGE: '정산 지갑 변경' }
export const APPROVAL_STATUS = { PENDING: '승인 대기', APPROVED: '승인', REJECTED: '반려' }
export const JOBS = { settlementJob: '정산', reconciliationJob: '대사', dailyStatJob: '집계', paymentExpireJob: '결제 만료' }
export const WITHDRAWAL_STATUS = { REQUESTED: '서명 전', SIGNED: '전송 대기', SENT: '전송됨', CONFIRMED: '확정', FAILED: '실패' }
export const WITHDRAWAL_SOURCE = { REFUND: '환불', SETTLEMENT: '정산 지급', MISMATCH: '불일치 환불' }
export const ROLE = { OPERATOR: '운영자', APPROVER: '승인자' }

export type Labels = Record<string, string>
/** 모르는 코드는 코드 그대로 보여 준다. */
export const label = (labels: Labels, code: string): string => labels[code] ?? code

const SUSPENSE = ['MANUAL_MATCH', 'ASSIGN_TO_MERCHANT', 'REFUND', 'NO_ACTION']
/** 불일치 유형별로 서버가 허용하는 조치(MismatchResolutionService.ALLOWED). 최종 판단은 서버가 한다. */
export const ALLOWED_RESOLUTIONS: Record<string, string[]> = {
  UNDETECTED_DEPOSIT: SUSPENSE, OVERPAYMENT: SUSPENSE, DUPLICATE_DEPOSIT: SUSPENSE, LATE_DEPOSIT: SUSPENSE,
  LOST_TRANSACTION: ['REVERSAL', 'NO_ACTION'],
}
