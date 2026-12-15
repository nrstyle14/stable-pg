package io.stablepg.refund

import io.stablepg.admin.AdminPrincipal
import io.stablepg.admin.ApprovalAction
import io.stablepg.admin.ApprovalActionHandler
import io.stablepg.admin.ApprovalView
import org.springframework.stereotype.Component

/** 승인 통제 환불(PAY-10)의 승인·반려를 환불에 적용한다. 승인 요청의 대상 ID가 refund.id다. */
@Component
internal class RefundApprovalHandler(private val refunds: RefundService) : ApprovalActionHandler {
    override val action = ApprovalAction.REFUND

    override fun onApproved(request: ApprovalView, approver: AdminPrincipal) = refunds.approve(request.targetId, approver)

    override fun onRejected(request: ApprovalView, approver: AdminPrincipal) = refunds.reject(request.targetId)
}
