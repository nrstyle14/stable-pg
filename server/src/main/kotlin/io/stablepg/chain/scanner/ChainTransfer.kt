package io.stablepg.chain.scanner

/** chain_transfer.direction. */
enum class TransferDirection { DEPOSIT, SWEEP, WITHDRAWAL }

/** 허용하지 않는 전송 상태 전이. */
class InvalidTransferTransitionException(from: TransferStatus, to: TransferStatus) :
    IllegalStateException("전송 상태를 $from 에서 $to 로 바꿀 수 없습니다")

/**
 * chain_transfer.status와 전이 표.
 * - DETECTED → CONFIRMED: 컨펌 수 충족(8.1의 6단계)
 * - DETECTED, CONFIRMED → ORPHANED: 리오그로 블록이 사라짐(8.2의 2단계)
 * - ORPHANED → DETECTED: 사라진 트랜잭션이 새 블록에 다시 포함됨. 같은 (tx_hash, log_index)이므로 같은 행을 되살린다.
 */
enum class TransferStatus {
    DETECTED, CONFIRMED, ORPHANED;

    fun canTransitionTo(to: TransferStatus): Boolean = to in TRANSITIONS.getValue(this)

    fun transitionTo(to: TransferStatus): TransferStatus {
        if (!canTransitionTo(to)) throw InvalidTransferTransitionException(this, to)
        return to
    }

    companion object {
        private val TRANSITIONS: Map<TransferStatus, Set<TransferStatus>> = mapOf(
            DETECTED to setOf(CONFIRMED, ORPHANED),
            CONFIRMED to setOf(ORPHANED),
            ORPHANED to setOf(DETECTED),
        )
    }
}

/**
 * 전송 분류(설계 8.1의 4단계). 어느 쪽에도 해당하지 않으면 null이고 저장하지 않는다.
 * - 수신이 입금 주소: DEPOSIT
 * - 송신이 입금 주소이고 수신이 수탁 지갑: SWEEP
 * - 송신이 수탁 지갑: WITHDRAWAL
 */
internal fun classify(log: TransferLog, depositAddresses: Set<String>, vaultAddress: String): TransferDirection? = when {
    log.to in depositAddresses -> TransferDirection.DEPOSIT
    log.from in depositAddresses && log.to == vaultAddress -> TransferDirection.SWEEP
    log.from == vaultAddress -> TransferDirection.WITHDRAWAL
    else -> null
}

/**
 * 이벤트 파티션 키(설계 7.1: 입금 주소). 출금에는 입금 주소가 없으므로 수신 주소를 쓴다.
 */
internal fun partitionKeyOf(direction: TransferDirection, from: String, to: String): String = when (direction) {
    TransferDirection.DEPOSIT -> to
    TransferDirection.SWEEP -> from
    TransferDirection.WITHDRAWAL -> to
}
