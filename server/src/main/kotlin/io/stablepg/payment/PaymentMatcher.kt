package io.stablepg.payment

import io.stablepg.chain.scanner.ChainTransferService
import io.stablepg.chain.scanner.TransferStatus
import io.stablepg.common.trace.LogContext
import io.stablepg.event.EventConsumerSupport
import io.stablepg.event.EventEnvelope
import io.stablepg.event.EventRecorder
import io.stablepg.event.EventType
import io.stablepg.event.IdempotentEventConsumer
import io.stablepg.event.Topics
import io.stablepg.ledger.FeeCalculator
import io.stablepg.ledger.Journals
import io.stablepg.ledger.LedgerQueryService
import io.stablepg.ledger.LedgerService
import io.stablepg.merchant.MerchantService
import io.stablepg.reconciliation.MismatchService
import io.stablepg.reconciliation.MismatchType
import io.stablepg.reconciliation.NewMismatch
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.support.Acknowledgment
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** transfer.* 이벤트 payload 중 매칭에 쓰는 값. */
internal data class DepositTransfer(val transferId: Long, val txHash: String, val toAddress: String, val amount: BigInteger)

/**
 * 입금 매칭과 승인(WP-08, 설계 7.4·8.2, 요구사항 PAY-04·05·07).
 * 모든 메서드는 컨슈머의 처리 트랜잭션 안에서 불린다. 결제 행을 먼저 잠가 취소·만료와 겹치지 않게 하고,
 * 상태 변경은 조건부 갱신(PaymentStatusService)으로 한다. 영향 행이 0이면 경합에서 진 것으로 보고 물러난다.
 *
 * DLQ에서 재처리한 이벤트는 그 사이 전송 상태가 바뀐 뒤에 올 수 있다. 전송의 현재 상태와 맞지 않는 이벤트는 건너뛴다(설계 8.2의 5번).
 * 상태를 읽은 뒤에 전송이 바뀌면 그 변경의 이벤트가 같은 파티션에서 뒤따라오므로 전송 행을 잠그지 않는다.
 *
 * 판정은 전송 하나 단위로 한다. 같은 주소의 여러 입금을 합산하지 않는다.
 */
@Component
internal class DepositMatcher(
    private val locks: PaymentLockRepository,
    private val status: PaymentStatusService,
    private val transfers: ChainTransferService,
    private val ledger: LedgerService,
    private val ledgerQuery: LedgerQueryService,
    private val mismatches: MismatchService,
    private val merchants: MerchantService,
    private val events: EventRecorder,
    private val reverter: PaymentReverter,
    private val jdbc: JdbcTemplate,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private data class Target(
        val id: Long, val paymentKey: String, val merchantId: Long, val orderNo: String,
        val amount: BigInteger, val feeAmount: BigInteger, val status: PaymentStatus, val expiresAt: Instant,
    )

    private fun lock(address: String): Target? = locks.lockByDepositAddress(address.lowercase())?.let {
        LogContext.setPaymentKey(it.paymentKey)
        Target(it.id!!, it.paymentKey, it.merchantId, it.orderNo, it.amount, it.feeAmount, it.status, it.expiresAt)
    }

    /** transfer.detected: 요청 금액과 일치하고 블록 시각이 만료 전이면 REQUESTED → DETECTED로 바꾸고 전송을 연결한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun onDetected(t: DepositTransfer) {
        val p = lock(t.toAddress) ?: return logNoPayment(t)
        if (isStale(t, "transfer.detected") { it == TransferStatus.DETECTED || it == TransferStatus.CONFIRMED }) return
        if (p.status != PaymentStatus.REQUESTED || t.amount != p.amount || isLate(p, t)) return
        if (transfers.hasOtherMatchedTransfer(p.id, t.transferId)) return
        if (status.changeStatus(p.id, PaymentStatus.REQUESTED, PaymentStatus.DETECTED, "입금 감지 tx=${t.txHash}", Actor.System)) {
            transfers.linkPayment(t.transferId, p.id)
        }
    }

    /**
     * transfer.confirmed: 연결된 결제면 승인한다. 아니면 결제 상태로 판정한다.
     * - 승인됐거나 다른 입금으로 감지된 결제: 중복 입금
     * - 만료·취소된 결제, 또는 블록 시각이 만료 시각과 같거나 늦은 입금: 지연 입금
     * - 요청 상태 결제: 적으면 과소 입금, 같거나 많으면 요청 금액으로 승인하고 초과분은 과다 입금
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun onConfirmed(t: DepositTransfer) {
        val p = lock(t.toAddress) ?: return logNoPayment(t)
        if (isStale(t, "transfer.confirmed") { it == TransferStatus.CONFIRMED }) return
        if (transfers.paymentOf(t.transferId) == p.id) {
            if (p.status == PaymentStatus.DETECTED) approve(p, t)
            return
        }
        when {
            p.status in SETTLED || (p.status == PaymentStatus.DETECTED) ->
                suspense(MismatchType.DUPLICATE_DEPOSIT, p, t, t.amount)
            p.status == PaymentStatus.EXPIRED || p.status == PaymentStatus.CANCELED || isLate(p, t) ->
                suspense(MismatchType.LATE_DEPOSIT, p, t, t.amount)
            t.amount < p.amount ->
                mismatches.open(mismatch(MismatchType.UNDERPAYMENT, p, t, p.amount - t.amount))
            else -> {
                if (!status.changeStatus(p.id, PaymentStatus.REQUESTED, PaymentStatus.DETECTED, "입금 확정 tx=${t.txHash}", Actor.System)) return
                transfers.linkPayment(t.transferId, p.id)
                approve(p, t)
                if (t.amount > p.amount) suspense(MismatchType.OVERPAYMENT, p, t, t.amount - p.amount)
            }
        }
    }

    /**
     * transfer.orphaned(설계 8.2의 4번): 감지 상태면 요청 상태로 되돌린다.
     * 승인된 결제면 PAYMENT_REVERTED 분개, 소실 트랜잭션 불일치, 요청 상태 복구, payment.reverted를 함께 기록한다.
     * 이 전송에 연결되지 않은 결제는 바꾸지 않는다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun onOrphaned(t: DepositTransfer) {
        val p = lock(t.toAddress) ?: return logNoPayment(t)
        // 되살아났지만 아직 확정 전이면 되돌린다. 뒤따르는 transfer.confirmed가 다시 승인한다.
        if (isStale(t, "transfer.orphaned") { it != TransferStatus.CONFIRMED }) return
        if (transfers.paymentOf(t.transferId) != p.id) {
            log.info("연결되지 않은 입금이 무효화되었습니다. 결제는 바꾸지 않습니다: transfer={} payment={}", t.transferId, p.id)
            return
        }
        when (p.status) {
            PaymentStatus.DETECTED -> {
                if (status.changeStatus(p.id, PaymentStatus.DETECTED, PaymentStatus.REQUESTED, "리오그로 입금 소실 tx=${t.txHash}", Actor.System)) {
                    transfers.unlinkPayment(t.transferId, p.id)
                }
            }
            PaymentStatus.APPROVED -> {
                val reason = "리오그로 승인 입금 소실 tx=${t.txHash}"
                if (!reverter.revert(p.id, p.paymentKey, p.merchantId, p.orderNo, p.amount, p.feeAmount, t.txHash, reason)) return
                mismatches.open(mismatch(MismatchType.LOST_TRANSACTION, p, t, p.amount))
                transfers.unlinkPayment(t.transferId, p.id)
            }
            else -> {
                // 환불이 진행된 결제는 전이 표상 되돌릴 수 없다. 불일치만 등록하고 운영자가 처리한다.
                mismatches.open(mismatch(MismatchType.LOST_TRANSACTION, p, t, p.amount))
                log.error("환불이 진행된 결제의 입금이 리오그로 소실되었습니다: payment={} status={}", p.id, p.status)
            }
        }
    }

    /** DETECTED → APPROVED, 수수료 확정, PAYMENT_APPROVED 분개, payment.approved를 같은 트랜잭션에 기록한다. */
    private fun approve(p: Target, t: DepositTransfer) {
        val merchant = merchants.findById(p.merchantId) ?: throw IllegalStateException("결제의 가맹점이 없습니다: ${p.merchantId}")
        if (!status.changeStatus(p.id, PaymentStatus.DETECTED, PaymentStatus.APPROVED, "컨펌 수 충족 tx=${t.txHash}", Actor.System)) return
        val fee = FeeCalculator.fee(p.amount, merchant.feeRateBps)
        // 승인 시각을 분개 시각과 같게 둔다. 따로 재면 자정 경계에서 결제와 원장의 날짜가 갈려 집계 검증(설계 9.6)이 실패한다.
        // 리오그로 되돌려진 뒤의 재승인은 다음 회차로 기록한다(설계 5.3). 기존 분개가 돌아오면 이번 승인이 원장에서 빠지므로 되돌리고 재시도한다.
        val journal = ledger.record(Journals.paymentApproved(p.id, p.merchantId, p.amount, fee, ledgerQuery.paymentAttempt(p.id)))
        check(journal.newlyRecorded) { "승인 분개가 이미 있습니다: paymentId=${p.id} attempt=${journal.attempt}" }
        val approvedAt = journal.createdAt
        jdbc.update("UPDATE payment SET fee_amount = ?, approved_at = ?, updated_at = ? WHERE id = ?", fee.toBigDecimal(), utc(approvedAt), utc(approvedAt), p.id)
        events.record(
            EventType.PAYMENT_APPROVED,
            p.paymentKey,
            mapOf(
                "merchantId" to p.merchantId,
                "paymentKey" to p.paymentKey,
                "orderNo" to p.orderNo,
                "amount" to p.amount.toString(),
                "feeAmount" to fee.toString(),
                "txHash" to t.txHash,
                "approvedAt" to EventEnvelope.display(approvedAt),
            ),
        )
    }

    /** 불일치를 등록하고, 새로 등록했으면 해당 금액을 SUSPENSE_RECEIVED로 분개한다. */
    private fun suspense(type: MismatchType, p: Target, t: DepositTransfer, amount: BigInteger) {
        val registered = mismatches.open(mismatch(type, p, t, amount))
        if (registered.created) ledger.record(Journals.suspenseReceived(registered.id, amount))
    }

    private fun mismatch(type: MismatchType, p: Target, t: DepositTransfer, diff: BigInteger) = NewMismatch(
        type = type,
        dedupKey = "transfer:${t.transferId}",
        merchantId = p.merchantId,
        paymentId = p.id,
        chainTransferId = t.transferId,
        diffAmount = diff,
    )

    /**
     * 입금이 만료 뒤에 들어왔는지(설계 8.6). 처리 시각이 아니라 입금이 들어간 블록의 시각으로 판단한다.
     * RPC 장애로 늦게 처리한 입금도 블록 시각이 만료 전이면 제때 들어온 입금이다. 블록 시각이 없는 이전 전송은 처리 시각을 쓴다.
     */
    private fun isLate(p: Target, t: DepositTransfer) = !(transfers.blockTime(t.transferId) ?: now()).isBefore(p.expiresAt)

    /** 이벤트가 전송의 현재 상태와 맞지 않으면 true. */
    private fun isStale(t: DepositTransfer, type: String, valid: (TransferStatus?) -> Boolean): Boolean {
        val current = transfers.statusOf(t.transferId)
        if (valid(current)) return false
        log.warn("전송의 현재 상태와 맞지 않는 이벤트를 건너뜁니다: type={} transfer={} current={}", type, t.transferId, current)
        return true
    }

    private fun logNoPayment(t: DepositTransfer) =
        log.warn("입금 주소에 해당하는 결제가 없습니다: transfer={} to={}", t.transferId, t.toAddress)

    private fun now(): Instant = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)

    private fun utc(i: Instant) = LocalDateTime.ofInstant(i, ZoneOffset.UTC)

    companion object {
        private val SETTLED = setOf(PaymentStatus.APPROVED, PaymentStatus.PARTIAL_REFUNDED, PaymentStatus.REFUNDED)
    }
}

/**
 * payment-matcher 컨슈머(설계 7.4). stablepg.chain.transfer의 DEPOSIT 전송만 처리하고 나머지는 건너뛴다.
 * stablepg.consumers.auto-startup=false면 리스너를 시작하지 않는다.
 */
@Component
internal class PaymentMatcherConsumer(support: EventConsumerSupport, private val matcher: DepositMatcher) :
    IdempotentEventConsumer(GROUP, support) {

    @KafkaListener(topics = [Topics.CHAIN_TRANSFER], groupId = GROUP, autoStartup = "\${stablepg.consumers.auto-startup:true}")
    fun onMessage(record: ConsumerRecord<String, String>, ack: Acknowledgment) {
        consume(record, ack)
    }

    override fun handle(event: EventEnvelope) {
        val payload = event.payload
        if (payload.path("direction").asText() != "DEPOSIT") return
        val transfer = DepositTransfer(
            transferId = payload.required("transferId").asLong(),
            txHash = payload.required("txHash").asText(),
            toAddress = payload.required("toAddress").asText(),
            amount = BigInteger(payload.required("amount").asText()),
        )
        when (event.eventType()) {
            EventType.TRANSFER_DETECTED -> matcher.onDetected(transfer)
            EventType.TRANSFER_CONFIRMED -> matcher.onConfirmed(transfer)
            EventType.TRANSFER_ORPHANED -> matcher.onOrphaned(transfer)
            else -> Unit
        }
    }

    companion object {
        const val GROUP = "payment-matcher"
    }
}
