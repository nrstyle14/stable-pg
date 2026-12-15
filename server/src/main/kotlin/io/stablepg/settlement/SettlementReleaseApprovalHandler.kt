package io.stablepg.settlement

import io.stablepg.admin.AdminPrincipal
import io.stablepg.admin.ApprovalAction
import io.stablepg.admin.ApprovalActionHandler
import io.stablepg.admin.ApprovalView
import org.springframework.stereotype.Component

/** 보류 해제 요청(STL-08)의 승인을 적용한다. 대상 ID는 settlement.id이고, 그 정산의 가맹점 단위로 해제한다. 반려는 바꿀 것이 없다. */
@Component
internal class SettlementReleaseApprovalHandler(private val settlements: SettlementService) : ApprovalActionHandler {
    override val action = ApprovalAction.SETTLEMENT_RELEASE

    override fun onApproved(request: ApprovalView, approver: AdminPrincipal) {
        settlements.release(request.targetId)
    }

    override fun onRejected(request: ApprovalView, approver: AdminPrincipal) = Unit
}
