package io.stablepg.settlement

/**
 * 정산 상태(STL-04). 전이는 이 표로만 한다.
 *
 * - CALCULATED → CONFIRMED: 지급액이 양수이고 보류가 아니다. SETTLEMENT_CONFIRMED 분개와 출금을 만든다.
 * - CALCULATED → CARRIED_OVER: 지급액이 0 이하다. 다음 기준일의 이월액이 된다(STL-03).
 * - CALCULATED → HELD: 가맹점이 보류 중이거나 정산 지갑으로 출금할 수 없다.
 * - HELD → CONFIRMED: 승인자가 보류 해제를 승인했다(STL-08). SETTLEMENT_CONFIRMED 분개와 출금을 만든다.
 * - CONFIRMED·PAYOUT_REQUESTED → PAID: 지급 출금이 확정됐다.
 * - CONFIRMED·PAYOUT_REQUESTED → PAYOUT_FAILED: 지급 출금이 실패로 확정됐다.
 * - PAYOUT_FAILED → PAYOUT_REQUESTED: 운영자가 지급을 다시 요청했다. 같은 출금 행을 다시 보내고 분개는 회차를 올린다.
 */
enum class SettlementStatus {
    CALCULATED, CONFIRMED, PAYOUT_REQUESTED, PAID, PAYOUT_FAILED, HELD, CARRIED_OVER;

    fun canTransitionTo(to: SettlementStatus): Boolean = to in TRANSITIONS.getValue(this)

    companion object {
        private val TRANSITIONS: Map<SettlementStatus, Set<SettlementStatus>> = mapOf(
            CALCULATED to setOf(CONFIRMED, CARRIED_OVER, HELD),
            CONFIRMED to setOf(PAID, PAYOUT_FAILED),
            PAYOUT_REQUESTED to setOf(PAID, PAYOUT_FAILED),
            PAYOUT_FAILED to setOf(PAYOUT_REQUESTED),
            HELD to setOf(CONFIRMED),
            PAID to emptySet(),
            CARRIED_OVER to emptySet(),
        )
    }
}

/** settlement_item.item_type. */
enum class SettlementItemType { PAYMENT, REFUND }
