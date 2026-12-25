package io.stablepg.chain.withdrawal

import io.stablepg.chain.scanner.ChainRpcClient
import io.stablepg.chain.scanner.ChainRpcException
import io.stablepg.chain.scanner.ChainTransferService
import io.stablepg.chain.scanner.GasFees
import io.stablepg.common.config.StablePgProperties
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigInteger
import java.util.concurrent.atomic.AtomicBoolean

/** 한 번 실행한 결과. 테스트와 로그용이다. */
data class WithdrawalRunResult(val signed: Int, val sent: Int, val confirmed: Int, val failed: Int, val waiting: Int)

/**
 * 출금 워커(설계 8.5, CHN-06, NFR-06).
 *
 * 한 번 실행할 때:
 * 1. 처음 실행이면 수탁 지갑의 nonce를 체인 값으로 맞춘다. 기동 후 한 번만 한다. 서명만 하고 보내지 못한 출금이 있으면
 *    그 nonce 다음부터 배정한다.
 * 2. 서명했거나 보낸 출금(SIGNED, SENT)을 정리한다. 스캐너가 WITHDRAWAL 전송을 확정했으면 CONFIRMED, 실패 영수증이
 *    컨펌 수만큼 쌓였으면 FAILED로 바꾸고, 같은 트랜잭션에서 원천 도메인에 알린다.
 * 3. SIGNED 출금은 저장된 서명 트랜잭션을 그대로 다시 보낸다. 새로 서명하지 않는다. 같은 nonce이므로 두 번 실행되지 않는다.
 * 4. 요청(REQUESTED) 출금에 nonce를 배정해 서명하고, SIGNED로 커밋한 뒤 보낸다. 보낸 뒤 SENT로 바꾼다.
 *    수탁 지갑 잔액(서명했지만 아직 블록에 들어가지 않은 출금액을 뺀 값)이 모자라면 실패시키지 않고 다음 실행까지 기다린다.
 *
 * RPC는 트랜잭션 밖에서 부른다. nonce는 wallet_nonce 행 잠금으로 배정한다.
 * 워커는 수수료를 올리지 않는다. 운영자가 [WithdrawalResendService]로 새로 서명해 SIGNED로 저장한 출금을 3번에서 보낼 뿐이다(CHN-07).
 */
@Service
class WithdrawalWorker internal constructor(
    private val store: WithdrawalStore,
    private val nonces: VaultNonceStore,
    private val wallet: VaultWallet,
    private val handlers: WithdrawalSourceHandlers,
    private val transfers: ChainTransferService,
    private val rpc: ChainRpcClient,
    private val properties: StablePgProperties,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val tx = TransactionTemplate(transactionManager)
    private val nonceSynced = AtomicBoolean(false)
    private val token get() = properties.token.normalizedAddress

    fun runOnce(): WithdrawalRunResult {
        syncNonceOnce()
        var confirmed = 0
        var failed = 0
        for (status in listOf(WithdrawalStatus.SIGNED, WithdrawalStatus.SENT)) {
            for (w in store.findByStatus(status, BATCH)) {
                when (isolated(w, "확정 처리") { settle(w) }) {
                    Settled.CONFIRMED -> confirmed++
                    Settled.FAILED -> failed++
                    else -> Unit
                }
            }
        }
        var sent = 0
        for (w in store.findByStatus(WithdrawalStatus.SIGNED, BATCH)) {
            // 서명을 저장한 뒤 보내지 못했거나 보낸 표시를 하지 못한 출금이다(설계 8.5의 4번). 같은 서명 트랜잭션을 그대로 다시 보낸다.
            log.info("서명한 출금 트랜잭션을 다시 보냅니다: withdrawalId={} nonce={} txHash={}", w.id, w.nonce, w.txHash)
            if (isolated(w, "재전송") { broadcast(w) } == true) sent++
        }
        val (signed, signedAndSent, waiting) = signRequested()
        return WithdrawalRunResult(signed, sent + signedAndSent, confirmed, failed, waiting)
    }

    /**
     * 출금 한 건의 처리 실패가 같은 실행의 다른 출금을 막지 않게 한다. 실패한 출금은 상태를 그대로 두고 다음 실행에서 다시 처리한다.
     * 원천 처리기 예외, 노드가 거부한 가스 추정 같은 한 건의 문제가 id 순서상 뒤의 출금을 모두 세우는 것을 막는다.
     */
    private fun <T> isolated(w: WithdrawalView, step: String, block: () -> T): T? = try {
        block()
    } catch (e: Exception) {
        log.warn("출금 {} 실패. 상태를 그대로 두고 다음 실행에서 다시 처리합니다: withdrawalId={} cause={}", step, w.id, e.toString())
        null
    }

    /** 1단계. 체인에서 조회한 nonce로 덮어쓰는 것은 기동 후 한 번뿐이다. */
    private fun syncNonceOnce() {
        if (nonceSynced.get()) return
        synchronized(nonceSynced) {
            if (nonceSynced.get()) return
            val chainNonce = rpc.transactionCount(wallet.address, pending = true).toLong()
            val next = tx.execute {
                val inFlight = store.maxInFlightNonce()?.plus(1) ?: 0L
                maxOf(chainNonce, inFlight).also { nonces.overwrite(wallet.address, it) }
            }!!
            log.info("수탁 지갑 nonce를 맞췄습니다: next={}", next)
            nonceSynced.set(true)
        }
    }

    private enum class Settled { CONFIRMED, FAILED, PENDING }

    /** 2단계. 출금 하나를 자기 트랜잭션에서 확정하거나 실패 처리한다. */
    private fun settle(w: WithdrawalView): Settled {
        val current = w.txHash ?: return Settled.PENDING
        // 수수료를 올려 재전송한 출금은 같은 nonce의 이전 트랜잭션이 들어갔을 수도 있다. 하나만 들어가므로 모두 확인한다.
        val hashes = listOf(current) + store.replacedHashes(w.id)
        for (hash in hashes) {
            val transfer = transfers.confirmedWithdrawal(hash) ?: continue
            if (transfer.toAddress != w.toAddress || transfer.amount != w.amount) {
                log.error("확정된 출금 전송이 출금 요청과 다릅니다. 확정하지 않습니다: withdrawalId={} txHash={}", w.id, hash)
                return Settled.PENDING
            }
            return if (finish(w, WithdrawalStatus.CONFIRMED, hash)) Settled.CONFIRMED else Settled.PENDING
        }
        val (hash, receipt) = hashes.firstNotNullOfOrNull { h -> rpc.receipt(h)?.let { h to it } } ?: return Settled.PENDING
        if (receipt.succeeded) return Settled.PENDING // 스캐너가 확정하면 다음 실행에서 CONFIRMED가 된다.
        if (rpc.blockNumber() - receipt.blockNumber < properties.chain.confirmations) return Settled.PENDING
        log.error("출금 트랜잭션이 실패 영수증으로 확정됐습니다: withdrawalId={} txHash={}", w.id, hash)
        return if (finish(w, WithdrawalStatus.FAILED, hash)) Settled.FAILED else Settled.PENDING
    }

    /** [minedHash]는 블록에 들어간 트랜잭션이다. 재전송 전 트랜잭션이 들어갔으면 출금의 해시를 그것으로 되돌린다. */
    private fun finish(w: WithdrawalView, to: WithdrawalStatus, minedHash: String): Boolean = tx.execute {
        val locked = store.lock(w.id) ?: return@execute false
        if (locked.status != WithdrawalStatus.SIGNED && locked.status != WithdrawalStatus.SENT) return@execute false
        check(store.changeStatus(locked.id, locked.status, to))
        if (locked.txHash != minedHash) store.restoreHash(locked.id, locked.txHash!!, minedHash)
        val done = locked.copy(status = to, txHash = minedHash)
        val handler = handlers.of(locked.source)
        if (to == WithdrawalStatus.CONFIRMED) handler.onCompleted(done) else handler.onFailed(done)
        true
    } == true

    /** 3단계와 4단계의 전송. 저장된 서명 트랜잭션을 그대로 보낸다. */
    private fun broadcast(w: WithdrawalView): Boolean {
        // 그 사이 운영자가 재전송해 바뀌었을 수 있으므로 서명 트랜잭션과 해시를 함께 읽는다.
        val (raw, hash) = store.signedTransaction(w.id) ?: return false
        try {
            rpc.sendRawTransaction(raw)
        } catch (e: ChainRpcException) {
            // 이미 받았거나 블록에 들어간 트랜잭션도 거부로 온다. 노드가 알면 보낸 것으로 본다.
            if (!rpc.transactionKnown(hash)) {
                tx.executeWithoutResult { store.countAttempt(w.id) }
                log.warn("출금 트랜잭션 전송 실패. 서명 트랜잭션을 그대로 두고 다음 실행에서 다시 보냅니다: withdrawalId={} cause={}", w.id, e.message)
                return false
            }
        }
        return tx.execute { store.markSent(w.id, hash) }!!
    }

    /** 4단계. 잔액 안에서 요청 순서대로 서명하고 보낸다. 반환값은 (서명, 서명 후 전송, 잔액 대기) 건수다. */
    private fun signRequested(): Triple<Int, Int, Int> {
        val requested = store.findByStatus(WithdrawalStatus.REQUESTED, BATCH)
        if (requested.isEmpty()) return Triple(0, 0, 0)
        val minedNonce = rpc.transactionCount(wallet.address, pending = false).toLong()
        var available = rpc.tokenBalance(token, wallet.address) - store.unminedAmount(minedNonce)
        val fees = rpc.gasFees()
        var signed = 0
        var sent = 0
        var waiting = 0
        for (w in requested) {
            if (w.amount > available) {
                waiting++
                continue
            }
            val signedWithdrawal = isolated(w, "서명") { sign(w, fees) } ?: continue
            signed++
            available -= w.amount
            log.info("출금 트랜잭션을 서명했습니다: withdrawalId={} nonce={} txHash={}", w.id, signedWithdrawal.nonce, signedWithdrawal.txHash)
            if (isolated(signedWithdrawal, "전송") { broadcast(signedWithdrawal) } == true) sent++
        }
        if (waiting > 0) log.info("수탁 지갑 잔액이 모자라 출금 {}건이 대기합니다", waiting)
        return Triple(signed, sent, waiting)
    }

    /** 출금 하나에 nonce를 배정하고 서명해 SIGNED로 커밋한다. 다른 처리가 먼저 가져갔으면 null. */
    private fun sign(w: WithdrawalView, fees: GasFees): WithdrawalView? {
        // 가스 추정은 트랜잭션 밖에서 한다. 노드가 거부하면(예: 수신 주소가 토큰에서 막힘) 예외로 이 출금만 건너뛴다.
        val gasLimit = rpc.estimateGas(wallet.address, token, wallet.transferData(w.toAddress, w.amount)) * GAS_HEADROOM_PERCENT / HUNDRED
        return tx.execute {
            val locked = store.lock(w.id)?.takeIf { it.status == WithdrawalStatus.REQUESTED } ?: return@execute null
            val nonce = nonces.allocate(wallet.address)
            val signedTx = wallet.signTransfer(
                TransferCall(locked.toAddress, locked.amount, nonce, gasLimit, fees.maxPriorityFeePerGas, fees.maxFeePerGas),
            )
            check(store.markSigned(locked.id, nonce, signedTx.raw, signedTx.hash))
            locked.copy(nonce = nonce, txHash = signedTx.hash, status = WithdrawalStatus.SIGNED)
        }
    }

    companion object {
        private const val BATCH = 100
        /** 가스 추정값에 더하는 여유. 추정 시점과 실행 시점의 상태 차이로 가스가 모자라지 않게 한다. */
        private val GAS_HEADROOM_PERCENT: BigInteger = BigInteger.valueOf(130)
        private val HUNDRED: BigInteger = BigInteger.valueOf(100)
    }
}

/**
 * 수탁 지갑 nonce(wallet_nonce). 배정은 행 잠금으로 직렬화하고, 저장된 값만 쓴다.
 * 체인 값으로 덮어쓰는 것은 워커가 기동 후 한 번만 한다([overwrite]).
 */
@Component
internal class VaultNonceStore(private val jdbc: JdbcTemplate) {

    fun overwrite(wallet: String, next: Long) {
        jdbc.update(
            "INSERT INTO wallet_nonce (wallet_address, next_nonce) VALUES (?, ?) ON DUPLICATE KEY UPDATE next_nonce = VALUES(next_nonce)",
            wallet, next,
        )
    }

    /** 호출자의 트랜잭션 안에서 부른다. */
    fun allocate(wallet: String): Long {
        val next = jdbc.query("SELECT next_nonce FROM wallet_nonce WHERE wallet_address = ? FOR UPDATE", { rs, _ -> rs.getLong(1) }, wallet)
            .firstOrNull() ?: throw IllegalStateException("수탁 지갑 nonce가 아직 맞춰지지 않았습니다")
        jdbc.update("UPDATE wallet_nonce SET next_nonce = ? WHERE wallet_address = ?", next + 1, wallet)
        return next
    }
}

/**
 * 출금 워커를 주기적으로 실행한다. stablepg.withdrawal-worker.enabled=false면 띄우지 않는다.
 * 스케줄러 스레드 하나에서 fixedDelay로 돌므로 한 인스턴스 안에서 겹치지 않는다. 출금 워커는 지갑당 하나만 띄운다(설계 8.5).
 */
@Component
@ConditionalOnProperty(name = ["stablepg.withdrawal-worker.enabled"], havingValue = "true", matchIfMissing = true)
internal class WithdrawalScheduler(private val worker: WithdrawalWorker) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelay = 2_000, initialDelay = 2_000)
    fun run() {
        try {
            val result = worker.runOnce()
            if (result != WithdrawalRunResult(0, 0, 0, 0, 0)) log.debug("출금 실행 결과: {}", result)
        } catch (e: Exception) {
            log.warn("출금 실행 실패. 다음 실행에서 이어서 처리합니다: {}", e.toString())
        }
    }
}
