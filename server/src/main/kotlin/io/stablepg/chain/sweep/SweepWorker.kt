package io.stablepg.chain.sweep

import io.stablepg.chain.scanner.ChainRpcClient
import io.stablepg.chain.scanner.ChainRpcException
import io.stablepg.common.config.StablePgProperties
import io.stablepg.common.trace.LogContext
import io.stablepg.payment.DepositAddressDirectory
import io.stablepg.payment.PaymentKeyDirectory
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** 한 번 실행한 결과. 테스트와 로그용이다. */
data class SweepRunResult(val sent: Int, val failed: Int, val retried: Int)

/**
 * 수집 워커(설계 8.4 2~3단계, 5단계).
 *
 * 한 번 실행할 때:
 * 1. 전송 중(SENT)인 수집을 점검한다. 블록에 들어갔지만 실패했으면 FAILED, 노드가 트랜잭션을 모르고
 *    [STALE_AFTER]가 지났으면 사라진 것으로 보고 REQUESTED로 되돌린다.
 * 2. 요청(REQUESTED)된 수집을 보낸다. 같은 입금 주소에 전송 중인 수집이 있으면 기다린다.
 *    입금 주소가 아직 위임되지 않았으면 서명 모듈에서 위임 서명을 받아 함께 싣고, 이미 위임됐으면 수집 함수만 부른다(CHN-15).
 *
 * RPC는 트랜잭션 밖에서 부른다. 릴레이어 nonce 배정, 서명, SENT 기록은 한 트랜잭션에서 하고,
 * 커밋한 뒤에 트랜잭션을 보낸다. 보내기 전에 중단되면 1단계가 사라진 트랜잭션으로 처리한다.
 */
@Service
class SweepWorker internal constructor(
    private val store: SweepStore,
    private val nonces: WalletNonceStore,
    private val signer: DelegationSigner,
    private val relayer: RelayerWallet,
    private val rpc: ChainRpcClient,
    private val deposits: DepositAddressDirectory,
    private val paymentKeys: PaymentKeyDirectory,
    private val properties: StablePgProperties,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val tx = TransactionTemplate(transactionManager)
    private val token get() = properties.token.normalizedAddress
    private val delegationCode get() = DELEGATION_PREFIX + properties.sweep.normalizedDelegateAddress.removePrefix("0x")

    fun runOnce(): SweepRunResult {
        var failed = 0
        var retried = 0
        val sent = store.findByStatus(SweepStatus.SENT, BATCH)
        val sentKeys = paymentKeys.findKeys(sent.map { it.paymentId })
        for (s in sent) {
            when (LogContext.payment(sentKeys[s.paymentId]) { checkSent(s) }) {
                Outcome.FAILED -> failed++
                Outcome.RETRY -> retried++
                else -> Unit
            }
        }
        val busy = store.findByStatus(SweepStatus.SENT, BATCH).mapTo(HashSet()) { it.depositAddress }
        var sentCount = 0
        val requested = store.findByStatus(SweepStatus.REQUESTED, BATCH)
        val requestedKeys = paymentKeys.findKeys(requested.map { it.paymentId })
        for (s in requested) {
            if (!busy.add(s.depositAddress)) continue
            when (LogContext.payment(requestedKeys[s.paymentId]) { send(s) }) {
                Outcome.SENT -> sentCount++
                Outcome.FAILED -> failed++
                Outcome.RETRY -> retried++
                Outcome.NONE -> Unit
            }
        }
        return SweepRunResult(sentCount, failed, retried)
    }

    private enum class Outcome { SENT, FAILED, RETRY, NONE }

    private fun checkSent(s: SweepRow): Outcome {
        val hash = s.txHash ?: return Outcome.NONE
        when (rpc.receiptSucceeded(hash)) {
            true -> return Outcome.NONE // 스캐너가 확정하면 CONFIRMED가 된다.
            false -> {
                log.error("수집 트랜잭션이 블록에서 실패했습니다: sweepId={} txHash={}", s.id, hash)
                return if (tx.execute { store.changeStatus(s.id, SweepStatus.SENT, SweepStatus.FAILED) } == true) Outcome.FAILED else Outcome.NONE
            }
            null -> Unit
        }
        if (Duration.between(s.updatedAt, Instant.now(clock)) < STALE_AFTER || rpc.transactionKnown(hash)) return Outcome.NONE
        // 보내기 전에 중단됐거나 멤풀에서 사라졌다. 같은 nonce를 다시 쓸 수 있도록 배정 값을 체인의 값으로 낮춘다.
        val chainNonce = rpc.transactionCount(relayer.address, pending = true)
        val reset = tx.execute {
            store.changeStatus(s.id, SweepStatus.SENT, SweepStatus.REQUESTED).also { if (it) nonces.lowerTo(relayer.address, chainNonce) }
        } == true
        if (reset) log.warn("수집 트랜잭션이 노드에 없어 다시 보냅니다: sweepId={} txHash={}", s.id, hash)
        return if (reset) Outcome.RETRY else Outcome.NONE
    }

    private fun send(s: SweepRow): Outcome {
        val account = deposits.findByPaymentId(s.paymentId)
        if (account == null || account.depositAddress != s.depositAddress) {
            log.error("수집 대상 결제의 입금 주소가 다릅니다: sweepId={} paymentId={}", s.id, s.paymentId)
            return fail(s)
        }
        if (rpc.tokenBalance(token, s.depositAddress).signum() == 0) {
            // 같은 주소의 앞선 수집이 이 입금까지 함께 옮겼거나, 리오그로 입금이 사라졌다.
            log.warn("입금 주소에 수집할 잔액이 없습니다: sweepId={} address={}", s.id, s.depositAddress)
            return fail(s)
        }
        val code = rpc.code(s.depositAddress)
        val authorization = when (code) {
            EMPTY_CODE -> signer.authorize(account.derivationIndex, s.depositAddress, rpc.transactionCount(s.depositAddress, pending = false))
            delegationCode -> null
            else -> {
                log.error("입금 주소에 수집 컨트랙트가 아닌 코드가 있습니다: sweepId={} address={}", s.id, s.depositAddress)
                return fail(s)
            }
        }
        val fees = rpc.gasFees()
        val chainNonce = rpc.transactionCount(relayer.address, pending = true)
        val signed = tx.execute {
            val locked = store.lock(s.id)?.takeIf { it.status == SweepStatus.REQUESTED } ?: return@execute null
            val nonce = nonces.allocate(relayer.address, chainNonce)
            val signed = relayer.signSweep(
                SweepCall(
                    depositAddress = locked.depositAddress,
                    token = token,
                    nonce = nonce,
                    gasLimit = if (authorization == null) GAS_LIMIT else GAS_LIMIT_WITH_AUTHORIZATION,
                    maxPriorityFeePerGas = fees.maxPriorityFeePerGas,
                    maxFeePerGas = fees.maxFeePerGas,
                    authorization = authorization,
                ),
            )
            check(store.changeStatus(locked.id, SweepStatus.REQUESTED, SweepStatus.SENT, txHash = signed.hash))
            nonce to signed
        } ?: return Outcome.NONE
        val (nonce, transaction) = signed
        try {
            rpc.sendRawTransaction(transaction.raw)
        } catch (e: ChainRpcException) {
            if (rpc.transactionKnown(transaction.hash)) return Outcome.SENT
            // 노드가 거부했다. 배정한 nonce를 돌려놓고 다음 실행에서 다시 보낸다.
            tx.execute {
                if (store.changeStatus(s.id, SweepStatus.SENT, SweepStatus.REQUESTED)) nonces.release(relayer.address, nonce)
            }
            log.warn("수집 트랜잭션 전송 실패. 다음 실행에서 다시 보냅니다: sweepId={} cause={}", s.id, e.message)
            return Outcome.RETRY
        }
        log.info("수집 트랜잭션을 보냈습니다: sweepId={} txHash={} delegation={}", s.id, transaction.hash, authorization != null)
        return Outcome.SENT
    }

    private fun fail(s: SweepRow): Outcome =
        if (tx.execute { store.changeStatus(s.id, SweepStatus.REQUESTED, SweepStatus.FAILED) } == true) Outcome.FAILED else Outcome.NONE

    companion object {
        private const val BATCH = 50
        private const val EMPTY_CODE = "0x"
        /** EIP-7702 위임 표시. 위임된 주소의 코드는 0xef0100 + 위임 대상 주소다. */
        private const val DELEGATION_PREFIX = "0xef0100"
        /** 수집 함수 호출(토큰 잔액 조회와 전송)의 가스 한도. 테스트 토큰 기준으로 잡은 값이며 실제 토큰에서 측정해 조정해야 한다. 쓴 만큼만 낸다. */
        private val GAS_LIMIT: BigInteger = BigInteger.valueOf(120_000)
        /** 위임 서명 하나의 기본 비용(25,000)을 더한 값. */
        private val GAS_LIMIT_WITH_AUTHORIZATION: BigInteger = BigInteger.valueOf(150_000)
        /** 이 시간이 지나도 노드가 모르는 SENT 트랜잭션은 사라진 것으로 본다. */
        val STALE_AFTER: Duration = Duration.ofMinutes(5)
    }
}

/**
 * 지갑별 nonce 직렬화(wallet_nonce). 배정은 행 잠금으로 직렬화한다.
 * 배정 값은 저장된 다음 값과 체인의 pending nonce 중 큰 값이다. 다른 경로로 보낸 트랜잭션이 있어도 겹치지 않는다.
 */
@Component
internal class WalletNonceStore(private val jdbc: JdbcTemplate) {

    /** 호출자의 트랜잭션 안에서 부른다. */
    fun allocate(wallet: String, chainPendingNonce: BigInteger): BigInteger {
        val stored = lock(wallet) ?: run {
            try {
                jdbc.update("INSERT INTO wallet_nonce (wallet_address, next_nonce) VALUES (?, ?)", wallet, chainPendingNonce.toLong())
            } catch (e: DuplicateKeyException) {
                // 다른 워커가 먼저 만들었다. 아래에서 잠근다.
            }
            lock(wallet)!!
        }
        val nonce = stored.max(chainPendingNonce)
        jdbc.update("UPDATE wallet_nonce SET next_nonce = ? WHERE wallet_address = ?", nonce.toLong() + 1, wallet)
        return nonce
    }

    /** 방금 배정한 nonce를 돌려놓는다. 그 사이 다른 배정이 있었으면 그대로 둔다. */
    fun release(wallet: String, nonce: BigInteger) {
        jdbc.update("UPDATE wallet_nonce SET next_nonce = ? WHERE wallet_address = ? AND next_nonce = ?", nonce.toLong(), wallet, nonce.toLong() + 1)
    }

    /** 사라진 트랜잭션의 nonce를 다시 쓰도록 다음 값을 체인 값까지 낮춘다. */
    fun lowerTo(wallet: String, chainPendingNonce: BigInteger) {
        jdbc.update("UPDATE wallet_nonce SET next_nonce = ? WHERE wallet_address = ? AND next_nonce > ?", chainPendingNonce.toLong(), wallet, chainPendingNonce.toLong())
    }

    private fun lock(wallet: String): BigInteger? =
        jdbc.query("SELECT next_nonce FROM wallet_nonce WHERE wallet_address = ? FOR UPDATE", { rs, _ -> BigInteger.valueOf(rs.getLong(1)) }, wallet).firstOrNull()
}

/** 수집 워커를 주기적으로 실행한다. stablepg.sweep-worker.enabled=false면 띄우지 않는다. */
@Component
@ConditionalOnProperty(name = ["stablepg.sweep-worker.enabled"], havingValue = "true", matchIfMissing = true)
internal class SweepScheduler(private val worker: SweepWorker) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelay = 2_000, initialDelay = 2_000)
    fun run() {
        try {
            val result = worker.runOnce()
            if (result != SweepRunResult(0, 0, 0)) log.debug("수집 실행 결과: {}", result)
        } catch (e: Exception) {
            log.warn("수집 실행 실패. 다음 실행에서 이어서 처리합니다: {}", e.toString())
        }
    }
}
