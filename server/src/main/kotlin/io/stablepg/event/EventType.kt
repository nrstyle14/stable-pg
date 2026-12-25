package io.stablepg.event

/** 설계 7.1의 토픽. DLQ 토픽은 원본 이름 뒤에 ".dlq"를 붙인다. */
object Topics {
    const val CHAIN_TRANSFER = "stablepg.chain.transfer"
    const val PAYMENT = "stablepg.payment"
    const val SETTLEMENT = "stablepg.settlement"
    const val RECON = "stablepg.recon"

    val ALL: List<String> = listOf(CHAIN_TRANSFER, PAYMENT, SETTLEMENT, RECON)

    const val DLQ_SUFFIX = ".dlq"

    fun dlqOf(topic: String): String = topic + DLQ_SUFFIX
}

/**
 * 설계 7.1의 이벤트 유형. wireName은 이벤트 본문의 type과 outbox_event.event_type에 쓴다.
 * 환불 이벤트는 같은 결제의 승인·환불 순서를 보장하려고 결제 토픽에 paymentKey를 키로 발행한다(EVT-04).
 */
enum class EventType(val wireName: String, val topic: String) {
    TRANSFER_DETECTED("transfer.detected", Topics.CHAIN_TRANSFER),
    TRANSFER_CONFIRMED("transfer.confirmed", Topics.CHAIN_TRANSFER),
    TRANSFER_ORPHANED("transfer.orphaned", Topics.CHAIN_TRANSFER),
    PAYMENT_APPROVED("payment.approved", Topics.PAYMENT),
    PAYMENT_EXPIRED("payment.expired", Topics.PAYMENT),
    PAYMENT_CANCELED("payment.canceled", Topics.PAYMENT),
    PAYMENT_REVERTED("payment.reverted", Topics.PAYMENT),
    REFUND_ACCEPTED("refund.accepted", Topics.PAYMENT),
    REFUND_COMPLETED("refund.completed", Topics.PAYMENT),
    REFUND_FAILED("refund.failed", Topics.PAYMENT),
    SETTLEMENT_CONFIRMED("settlement.confirmed", Topics.SETTLEMENT),
    SETTLEMENT_PAID("settlement.paid", Topics.SETTLEMENT),
    SETTLEMENT_PAYOUT_FAILED("settlement.payout_failed", Topics.SETTLEMENT),
    MISMATCH_OPENED("mismatch.opened", Topics.RECON),
    MISMATCH_RESOLVED("mismatch.resolved", Topics.RECON),
    ;

    companion object {
        private val BY_WIRE_NAME = entries.associateBy { it.wireName }

        fun fromWireName(name: String): EventType =
            BY_WIRE_NAME[name] ?: throw IllegalArgumentException("알 수 없는 이벤트 유형입니다: $name")
    }
}
