package io.stablepg.refund

import io.stablepg.admin.AdminAccess
import io.stablepg.admin.AdminPaging
import io.stablepg.admin.AdminPrincipal
import io.stablepg.admin.AdminRole
import io.stablepg.admin.AuditLogService
import io.stablepg.admin.AuditTarget
import io.stablepg.payment.PaymentController
import io.stablepg.payment.PaymentRefundService
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController
import java.math.BigInteger

/**
 * 백오피스 환불 요청(ADM-04). 가맹점 API와 같은 접수 흐름을 타고, 요청자는 ADMIN:{id}로 남는다.
 * 승인 통제 대상이면 PENDING_APPROVAL이 되고 requested_by가 이 운영자인 승인 요청이 생긴다.
 *
 * 멱등키는 가맹점 API와 같은 (merchant_id, idempotency_key) 유일 제약을 쓰므로, 가맹점이 보낸 키와 겹치지 않게
 * 앞에 "admin:"을 붙여 저장한다. 그래서 헤더 값은 58자까지다.
 */
@RestController
@AdminAccess(AdminRole.OPERATOR)
internal class RefundAdminController(
    private val refunds: RefundService,
    private val payments: PaymentRefundService,
    private val audit: AuditLogService,
) {

    @PostMapping("/admin/v1/payments/{paymentKey}/refunds")
    fun request(
        admin: AdminPrincipal,
        @PathVariable paymentKey: String,
        @RequestHeader(PaymentController.IDEMPOTENCY_KEY, required = false) idempotencyKey: String?,
        @RequestBody request: CreateRefundRequest,
    ): ResponseEntity<RefundApiResponse> {
        val key = idempotencyKey?.takeIf { it.isNotBlank() && it.length <= 64 - KEY_PREFIX.length }
            ?: throw AdminPaging.invalid("${PaymentController.IDEMPOTENCY_KEY} 헤더는 1~${64 - KEY_PREFIX.length}자로 반드시 보내야 합니다.")
        val amount = request.amount?.takeIf { AMOUNT.matches(it) } ?: throw AdminPaging.invalid("amount: 1 이상의 정수 문자열이어야 합니다(최대 38자리).")
        val toAddress = request.toAddress?.takeIf { ADDRESS.matches(it) } ?: throw AdminPaging.invalid("toAddress: 0x로 시작하는 40자리 16진수 주소여야 합니다.")
        val reason = request.reason?.trim()?.takeIf { it.isNotEmpty() }
        if (reason != null && reason.length > 200) throw AdminPaging.invalid("reason: 200자 이하여야 합니다.")
        val merchantId = payments.merchantOf(paymentKey) ?: throw AdminPaging.notFound("결제를 찾을 수 없습니다.")

        val refund = refunds.request(
            merchantId,
            KEY_PREFIX + key,
            RefundCommand(paymentKey, BigInteger(amount), toAddress, reason),
            RefundRequester.Admin(admin),
        ) { refundId, view ->
            // 접수 트랜잭션 안에서 부른다. 접수와 감사 로그가 함께 커밋된다.
            audit.record(
                admin, "REFUND_REQUEST", AuditTarget.REFUND, refundId, null,
                mapOf(
                    "refundKey" to view.refundKey,
                    "paymentKey" to view.paymentKey,
                    "amount" to view.amount.toString(),
                    "toAddress" to view.toAddress,
                    "reason" to view.reason,
                    "status" to view.status.name,
                ),
            )
        }
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(
            RefundApiResponse(refund.refundKey, refund.paymentKey, refund.amount.toString(), refund.status.name, refund.reason, refund.txHash),
        )
    }

    companion object {
        const val KEY_PREFIX = "admin:"
        private val AMOUNT = Regex("^[1-9][0-9]{0,37}$")
        private val ADDRESS = Regex("^0x[0-9a-fA-F]{40}$")
    }
}
