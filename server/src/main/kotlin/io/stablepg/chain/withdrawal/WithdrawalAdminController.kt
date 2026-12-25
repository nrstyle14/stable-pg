package io.stablepg.chain.withdrawal

import io.stablepg.admin.AdminAccess
import io.stablepg.admin.AdminPage
import io.stablepg.admin.AdminPaging
import io.stablepg.admin.AdminPrincipal
import io.stablepg.admin.AdminRole
import io.stablepg.admin.AuditLogService
import io.stablepg.admin.AuditTarget
import io.stablepg.chain.scanner.ChainRpcClient
import io.stablepg.chain.scanner.GasFees
import io.stablepg.common.error.ErrorCode
import io.stablepg.common.error.StablePgException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** resendable이 false면 아직 서명하지 않은 출금이라 재전송할 트랜잭션이 없다. */
data class AdminStuckWithdrawal(
    val id: Long, val sourceType: String, val sourceId: Long, val toAddress: String, val amount: String, val nonce: Long?, val txHash: String?,
    val status: String, val attempt: Int, val resendCount: Int, val resendable: Boolean, val createdAt: Instant, val updatedAt: Instant,
) {
    companion object {
        internal fun of(s: StuckWithdrawal) = with(s.withdrawal) {
            AdminStuckWithdrawal(
                id, source.name, sourceId, toAddress, amount.toString(), nonce, txHash, status.name, s.attempt, s.resendCount,
                status in WithdrawalResendService.RESENDABLE, s.createdAt, s.updatedAt,
            )
        }
    }
}

data class AdminWithdrawalResent(val id: Long, val nonce: Long, val previousTxHash: String, val txHash: String)

/**
 * 오래 확정되지 않은 출금의 조회와 재전송(CHN-07, 설계 8.5의 7번). 기준 시간은 멈춘 출금 지표([WithdrawalStuckMetric])와 같다.
 *
 * 재전송은 같은 nonce로 수수료만 올려 다시 서명해 SIGNED로 저장하는 데까지다. 전송은 출금 워커가 저장된 트랜잭션으로 한다.
 * 다시 서명하면 마지막 상태 변경 시각이 새로워지므로, 동시에 두 번 눌러도 한 번만 되고 기준 시간이 다시 지나야 또 할 수 있다.
 * 수수료는 상한(stablepg.withdrawal.resend-max-fee-gwei)까지만 올린다.
 * 스케줄러가 부르지 않는다. 운영자의 요청으로만 실행된다.
 */
@Service
internal class WithdrawalResendService(
    private val store: WithdrawalStore,
    private val wallet: VaultWallet,
    private val rpc: ChainRpcClient,
    private val audit: AuditLogService,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
    @Value("\${stablepg.metrics.withdrawal-stuck-minutes}") stuckMinutes: Long,
    @Value("\${stablepg.withdrawal.resend-max-fee-gwei}") maxFeeGwei: BigDecimal,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val tx = TransactionTemplate(transactionManager)
    private val threshold = Duration.ofMinutes(stuckMinutes)
    private val maxFee = maxFeeGwei.movePointRight(9).toBigInteger()

    init {
        require(maxFee.signum() > 0) { "stablepg.withdrawal.resend-max-fee-gwei는 양수여야 합니다" }
    }

    fun stuck(afterId: Long, limit: Int): List<StuckWithdrawal> = store.findStuck(before(), afterId, limit)

    fun resend(id: Long, admin: AdminPrincipal): AdminWithdrawalResent {
        val seen = store.find(id) ?: throw AdminPaging.notFound("출금을 찾을 수 없습니다.")
        requireResendable(seen)
        // RPC는 트랜잭션 밖에서 부른다. 확인한 뒤에 이전 트랜잭션이 들어가도, 새 트랜잭션은 같은 nonce라 거부되고 워커가 이전 해시로 확정한다.
        if (rpc.transactionCount(wallet.address, pending = false).toLong() > seen.nonce!!) {
            throw invalid("이 nonce의 트랜잭션이 이미 블록에 들어갔습니다. 확정 처리를 기다리세요.")
        }
        val network = rpc.gasFees()
        return tx.execute {
            val locked = store.lockWithTimes(id)!!
            val w = locked.withdrawal
            requireResendable(w)
            if (w.nonce != seen.nonce) throw invalid("그 사이 출금이 다시 요청됐습니다. 목록을 새로 읽으세요.")
            if (!locked.updatedAt.isBefore(before())) throw invalid("마지막 상태 변경 뒤 ${threshold.toMinutes()}분이 지나야 재전송할 수 있습니다.")
            val raw = store.signedTransaction(id)!!.first
            val old = wallet.feesOf(raw)
            // 우선 수수료는 최대 수수료를 넘지 않으므로 최대 수수료만 확인하면 된다.
            if (raise(old.maxFeePerGas) > maxFee) {
                throw invalid("수수료를 더 올리면 상한(가스당 ${maxFee.toBigDecimal().movePointLeft(9).stripTrailingZeros().toPlainString()} gwei)을 넘습니다. 네트워크 상태를 확인하고, 필요하면 상한 설정을 올리세요.")
            }
            val fees = GasFees(
                raise(old.maxPriorityFeePerGas).max(network.maxPriorityFeePerGas.min(maxFee)),
                raise(old.maxFeePerGas).max(network.maxFeePerGas.min(maxFee)),
            )
            val signed = wallet.resign(raw, fees)
            store.replaceSigned(w, signed.raw, signed.hash)
            audit.record(admin, "WITHDRAWAL_RESEND", AuditTarget.WITHDRAWAL, id, describe(w.status, w.txHash!!, old), describe(WithdrawalStatus.SIGNED, signed.hash, fees))
            log.info("운영자가 수수료를 올려 출금을 다시 서명했습니다: withdrawalId={} nonce={} {} -> {}", id, w.nonce, w.txHash, signed.hash)
            AdminWithdrawalResent(id, w.nonce!!, w.txHash, signed.hash)
        }!!
    }

    private fun requireResendable(w: WithdrawalView) {
        if (w.status !in RESENDABLE) throw invalid("서명했거나 보낸 출금만 재전송할 수 있습니다: ${w.status}")
    }

    private fun describe(status: WithdrawalStatus, txHash: String, fees: GasFees) = mapOf(
        "status" to status.name, "txHash" to txHash,
        "maxPriorityFeePerGas" to fees.maxPriorityFeePerGas.toString(), "maxFeePerGas" to fees.maxFeePerGas.toString(),
    )

    private fun before(): Instant = clock.instant().minus(threshold)

    private fun invalid(message: String) = StablePgException(ErrorCode.INVALID_STATUS, message)

    companion object {
        val RESENDABLE = setOf(WithdrawalStatus.SIGNED, WithdrawalStatus.SENT)

        /** 노드는 두 수수료가 모두 10% 이상 올라야 같은 nonce의 교체를 받는다. 여유를 두어 12.5%를 올리고 올림한다. */
        fun raise(fee: BigInteger): BigInteger = (fee * BigInteger.valueOf(1125) + BigInteger.valueOf(999)) / BigInteger.valueOf(1000)
    }
}

@RestController
@AdminAccess(AdminRole.OPERATOR)
internal class WithdrawalAdminController(private val service: WithdrawalResendService) {

    @GetMapping("/admin/v1/withdrawals")
    fun stuck(@RequestParam(required = false) cursor: String?, @RequestParam(required = false) limit: Int?): AdminPage<AdminStuckWithdrawal> {
        val size = AdminPaging.limit(limit)
        val rows = service.stuck(AdminPaging.idCursor(cursor) ?: 0, size + 1).map(AdminStuckWithdrawal::of)
        return AdminPaging.page(rows, size) { it.id.toString() }
    }

    @PostMapping("/admin/v1/withdrawals/{id}/resend")
    fun resend(principal: AdminPrincipal, @PathVariable id: Long): AdminWithdrawalResent = service.resend(id, principal)
}
