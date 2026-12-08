package io.stablepg.reconciliation

import io.stablepg.event.EventRecorder
import io.stablepg.event.EventType
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/**
 * 요구사항 5.2의 불일치 유형. recon_mismatch.type에 이름 그대로 저장한다.
 * DB 설계는 "8개 유형"이라고만 하고 코드값을 정하지 않아, 유형 이름을 영문으로 옮겨 정했다.
 */
enum class MismatchType {
    UNDETECTED_DEPOSIT, // 미감지 입금
    UNDERPAYMENT, // 과소 입금
    OVERPAYMENT, // 과다 입금
    DUPLICATE_DEPOSIT, // 중복 입금
    LATE_DEPOSIT, // 지연 입금
    LOST_TRANSACTION, // 소실 트랜잭션
    WITHDRAWAL_MISMATCH, // 출금 불일치
    SETTLEMENT_MISSING, // 정산 누락
}

data class NewMismatch(
    val type: MismatchType,
    /** 유형별 원인 식별자. 같은 (유형, 원인)은 한 번만 등록된다. */
    val dedupKey: String,
    val merchantId: Long?,
    val paymentId: Long?,
    val chainTransferId: Long?,
    val diffAmount: BigInteger,
)

/** 등록 결과. created가 false면 같은 원인의 불일치가 이미 있었다. */
data class RegisteredMismatch(val id: Long, val created: Boolean)

/** 불일치 등록 공개 서비스(REC-02). 실시간 등록 건은 recon_run_id가 비어 있다. */
interface MismatchService {
    /**
     * OPEN 상태로 등록하고 mismatch.opened를 기록한다. 호출자의 트랜잭션에 참여한다.
     * (type, dedup_key) 유일 제약으로 중복 등록을 막고, 이미 있으면 기존 행을 돌려준다.
     */
    fun open(mismatch: NewMismatch): RegisteredMismatch
}

@Service
internal class JdbcMismatchService(
    private val jdbc: JdbcTemplate,
    private val events: EventRecorder,
    private val clock: Clock,
) : MismatchService {

    @Transactional(propagation = Propagation.MANDATORY)
    override fun open(mismatch: NewMismatch): RegisteredMismatch {
        require(mismatch.dedupKey.isNotBlank() && mismatch.dedupKey.length <= 100) { "dedup_key는 1~100자여야 합니다" }
        require(mismatch.diffAmount.signum() >= 0) { "차이 금액은 음수일 수 없습니다" }
        val now = LocalDateTime.ofInstant(Instant.now(clock).truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC)
        try {
            jdbc.update(
                "INSERT INTO recon_mismatch (type, dedup_key, merchant_id, payment_id, chain_transfer_id, diff_amount, status, created_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, 'OPEN', ?)",
                mismatch.type.name, mismatch.dedupKey, mismatch.merchantId, mismatch.paymentId, mismatch.chainTransferId,
                mismatch.diffAmount.toBigDecimal(), now,
            )
        } catch (e: DuplicateKeyException) {
            val existing = jdbc.queryForObject(
                "SELECT id FROM recon_mismatch WHERE type = ? AND dedup_key = ? FOR SHARE",
                Long::class.java, mismatch.type.name, mismatch.dedupKey,
            )!!
            return RegisteredMismatch(existing, created = false)
        }
        val id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long::class.java)!!
        events.record(
            EventType.MISMATCH_OPENED,
            // 설계 7.1: recon 토픽의 키는 가맹점 ID. 가맹점을 모르는 불일치는 유형 이름을 키로 쓴다.
            mismatch.merchantId?.toString() ?: mismatch.type.name,
            mapOf(
                "mismatchId" to id,
                "type" to mismatch.type.name,
                "merchantId" to mismatch.merchantId,
                "paymentId" to mismatch.paymentId,
                "chainTransferId" to mismatch.chainTransferId,
                "diffAmount" to mismatch.diffAmount.toString(),
            ),
        )
        return RegisteredMismatch(id, created = true)
    }
}
