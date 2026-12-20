package io.stablepg.payment

import io.stablepg.common.config.StablePgProperties
import io.stablepg.common.error.ErrorCode
import io.stablepg.common.error.StablePgException
import io.stablepg.common.trace.LogContext
import io.stablepg.merchant.MerchantView
import io.stablepg.refund.RefundSummary
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.math.BigInteger
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.ZoneId

/** 결제 생성 요청 본문(설계 6.2). 금액은 토큰 최소 단위의 정수 문자열이다. */
data class CreatePaymentRequest(val orderNo: String?, val amount: String?)

/** 결제 생성 응답(설계 6.2). */
data class PaymentCreatedResponse(
    val paymentKey: String,
    val orderNo: String,
    val amount: String,
    val status: String,
    val depositAddress: String,
    val tokenAddress: String,
    val chainId: Long,
    val expiresAt: String,
)

/** 결제 조회·취소 응답. 환불 내역을 함께 담는다(PAY-03). */
data class PaymentResponse(
    val paymentKey: String,
    val orderNo: String,
    val amount: String,
    val status: String,
    val depositAddress: String,
    val tokenAddress: String,
    val chainId: Long,
    val expiresAt: String,
    val approvedAt: String?,
    val refunds: List<RefundResponse>,
)

data class RefundResponse(
    val refundKey: String,
    val amount: String,
    val status: String,
    val createdAt: String,
    val completedAt: String?,
)

@RestController
@RequestMapping("/api/v1/payments")
internal class PaymentController(
    private val payments: PaymentService,
    private val properties: StablePgProperties,
) {

    @PostMapping
    fun create(
        merchant: MerchantView,
        @RequestHeader(IDEMPOTENCY_KEY, required = false) idempotencyKey: String?,
        @RequestBody request: CreatePaymentRequest,
    ): ResponseEntity<PaymentCreatedResponse> {
        val key = idempotencyKey?.takeIf { it.isNotBlank() && it.length <= 64 }
            ?: throw invalid("$IDEMPOTENCY_KEY 헤더는 1~64자로 반드시 보내야 합니다.")
        val payment = payments.create(merchant, key, validate(request))
        LogContext.setPaymentKey(payment.paymentKey)
        return ResponseEntity.status(HttpStatus.CREATED).body(
            PaymentCreatedResponse(
                paymentKey = payment.paymentKey,
                orderNo = payment.orderNo,
                amount = payment.amount.toString(),
                status = payment.status.name,
                depositAddress = payment.depositAddress,
                tokenAddress = properties.token.normalizedAddress,
                chainId = properties.chain.id,
                expiresAt = display(payment.expiresAt),
            ),
        )
    }

    @GetMapping("/{paymentKey}")
    fun get(merchant: MerchantView, @PathVariable paymentKey: String): PaymentResponse =
        response(payments.get(merchant.id, paymentKey))

    @GetMapping(params = ["orderNo"])
    fun getByOrderNo(merchant: MerchantView, @RequestParam orderNo: String): PaymentResponse =
        response(payments.getByOrderNo(merchant.id, orderNo))

    @PostMapping("/{paymentKey}/cancel")
    fun cancel(merchant: MerchantView, @PathVariable paymentKey: String): PaymentResponse =
        response(payments.cancel(merchant.id, paymentKey))

    private fun validate(request: CreatePaymentRequest): CreatePaymentCommand {
        val orderNo = request.orderNo?.takeIf { it.isNotBlank() && it.length <= 64 }
            ?: throw invalid("orderNo: 1~64자여야 합니다.")
        val amount = request.amount?.takeIf { AMOUNT.matches(it) }
            ?: throw invalid("amount: 1 이상의 정수 문자열이어야 합니다(최대 38자리).")
        return CreatePaymentCommand(orderNo, BigInteger(amount))
    }

    private fun response(detail: PaymentDetail): PaymentResponse {
        val p = detail.payment
        LogContext.setPaymentKey(p.paymentKey) // 주문번호 조회는 경로에 결제 키가 없다.
        return PaymentResponse(
            paymentKey = p.paymentKey,
            orderNo = p.orderNo,
            amount = p.amount.toString(),
            status = p.status.name,
            depositAddress = p.depositAddress,
            tokenAddress = properties.token.normalizedAddress,
            chainId = properties.chain.id,
            expiresAt = display(p.expiresAt),
            approvedAt = p.approvedAt?.let(::display),
            refunds = detail.refunds.map(::refund),
        )
    }

    private fun refund(r: RefundSummary) = RefundResponse(
        refundKey = r.refundKey,
        amount = r.amount.toString(),
        status = r.status,
        createdAt = display(r.createdAt),
        completedAt = r.completedAt?.let(::display),
    )

    private fun invalid(message: String) = StablePgException(ErrorCode.INVALID_REQUEST, message)

    companion object {
        const val IDEMPOTENCY_KEY = "Idempotency-Key"
        private val AMOUNT = Regex("^[1-9][0-9]{0,37}$")

        /**
         * 응답 시각은 설계 6.2의 예시처럼 KST 오프셋(+09:00)을 붙인 ISO-8601 문자열로 쓴다. 저장은 UTC다.
         * Jackson의 날짜 직렬화는 공통 시간대(UTC)로 바꿔 버리므로 문자열로 직접 만든다.
         */
        private val DISPLAY_ZONE: ZoneId = ZoneId.of("Asia/Seoul")

        fun display(instant: Instant): String =
            DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(instant.atZone(DISPLAY_ZONE).toOffsetDateTime())
    }
}
