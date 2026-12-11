package io.stablepg.refund

import io.stablepg.common.error.ErrorCode
import io.stablepg.common.error.StablePgException
import io.stablepg.merchant.MerchantView
import io.stablepg.payment.PaymentController
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController
import java.math.BigInteger

/** 환불 요청 본문(설계 6.2). reason은 선택값이며 200자까지 저장한다. */
data class CreateRefundRequest(val amount: String?, val toAddress: String?, val reason: String?)

/** 환불 응답(설계 6.2). */
data class RefundApiResponse(
    val refundKey: String,
    val paymentKey: String,
    val amount: String,
    val status: String,
    val reason: String?,
    val txHash: String?,
)

/** 가맹점 환불 API(PAY-08, 09). 인증은 /api/v1 아래 모든 경로에 걸린 서명 검증 필터가 한다. */
@RestController
internal class RefundController(private val refunds: RefundService) {

    @PostMapping("/api/v1/payments/{paymentKey}/refunds")
    fun request(
        merchant: MerchantView,
        @PathVariable paymentKey: String,
        @RequestHeader(PaymentController.IDEMPOTENCY_KEY, required = false) idempotencyKey: String?,
        @RequestBody request: CreateRefundRequest,
    ): ResponseEntity<RefundApiResponse> {
        val key = idempotencyKey?.takeIf { it.isNotBlank() && it.length <= 64 }
            ?: throw invalid("${PaymentController.IDEMPOTENCY_KEY} 헤더는 1~64자로 반드시 보내야 합니다.")
        val refund = refunds.request(merchant.id, key, validate(paymentKey, request))
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(response(refund))
    }

    @GetMapping("/api/v1/refunds/{refundKey}")
    fun get(merchant: MerchantView, @PathVariable refundKey: String): RefundApiResponse =
        response(refunds.get(merchant.id, refundKey))

    private fun validate(paymentKey: String, request: CreateRefundRequest): RefundCommand {
        val amount = request.amount?.takeIf { AMOUNT.matches(it) }
            ?: throw invalid("amount: 1 이상의 정수 문자열이어야 합니다(최대 38자리).")
        val toAddress = request.toAddress?.takeIf { ADDRESS.matches(it) }
            ?: throw invalid("toAddress: 0x로 시작하는 40자리 16진수 주소여야 합니다.")
        val reason = request.reason?.trim()?.takeIf { it.isNotEmpty() }
        if (reason != null && reason.length > 200) throw invalid("reason: 200자 이하여야 합니다.")
        return RefundCommand(paymentKey, BigInteger(amount), toAddress, reason)
    }

    private fun response(r: RefundView) = RefundApiResponse(
        refundKey = r.refundKey,
        paymentKey = r.paymentKey,
        amount = r.amount.toString(),
        status = r.status.name,
        reason = r.reason,
        txHash = r.txHash,
    )

    private fun invalid(message: String) = StablePgException(ErrorCode.INVALID_REQUEST, message)

    companion object {
        private val AMOUNT = Regex("^[1-9][0-9]{0,37}$")
        private val ADDRESS = Regex("^0x[0-9a-fA-F]{40}$")
    }
}
