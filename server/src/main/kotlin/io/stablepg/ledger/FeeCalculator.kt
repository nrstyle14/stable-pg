package io.stablepg.ledger

import java.math.BigInteger

/** 설계 문서 5.3의 수수료 계산. 나눗셈은 모두 소수점 이하를 버린다. */
object FeeCalculator {
    private val BPS_DENOMINATOR: BigInteger = BigInteger.valueOf(10_000)

    /** 수수료 F = A × fee_rate_bps ÷ 10000, 소수점 이하 버림. */
    fun fee(approvedAmount: BigInteger, feeRateBps: Int): BigInteger {
        require(approvedAmount.signum() > 0) { "승인액은 0보다 커야 합니다: $approvedAmount" }
        require(feeRateBps in 0..10_000) { "수수료율은 0~10000bps여야 합니다: $feeRateBps" }
        return approvedAmount * BigInteger.valueOf(feeRateBps.toLong()) / BPS_DENOMINATOR
    }

    /**
     * 부분 환불의 환급 수수료 f = F × R ÷ A, 소수점 이하 버림.
     * 이번 환불로 누적 환불액이 A에 도달하면 아직 환급하지 않은 수수료 전부를 돌려준다.
     *
     * @param refundedBefore 이번 환불 전까지의 누적 환불액
     * @param feeRefundedBefore 이번 환불 전까지 환급한 수수료 합계
     */
    fun refundFee(
        approvedAmount: BigInteger,
        fee: BigInteger,
        refundAmount: BigInteger,
        refundedBefore: BigInteger,
        feeRefundedBefore: BigInteger,
    ): BigInteger {
        require(approvedAmount.signum() > 0) { "승인액은 0보다 커야 합니다: $approvedAmount" }
        require(fee.signum() >= 0 && fee <= approvedAmount) { "수수료가 범위를 벗어났습니다: $fee" }
        require(refundAmount.signum() > 0) { "환불액은 0보다 커야 합니다: $refundAmount" }
        require(refundedBefore.signum() >= 0) { "누적 환불액은 음수일 수 없습니다: $refundedBefore" }
        require(feeRefundedBefore.signum() >= 0 && feeRefundedBefore <= fee) {
            "환급한 수수료 합계가 범위를 벗어났습니다: $feeRefundedBefore"
        }
        val refundedAfter = refundedBefore + refundAmount
        require(refundedAfter <= approvedAmount) { "누적 환불액 $refundedAfter 이 승인액 $approvedAmount 을 넘습니다" }

        if (refundedAfter == approvedAmount) return fee - feeRefundedBefore
        return (fee * refundAmount / approvedAmount).min(fee - feeRefundedBefore)
    }
}
