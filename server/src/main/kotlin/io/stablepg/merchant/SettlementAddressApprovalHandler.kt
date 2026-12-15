package io.stablepg.merchant

import io.stablepg.admin.AdminPrincipal
import io.stablepg.admin.ApprovalAction
import io.stablepg.admin.ApprovalActionHandler
import io.stablepg.admin.ApprovalView
import org.springframework.stereotype.Component

/** 정산 지갑 변경 요청(ADM-09)의 승인을 가맹점에 적용한다. 대상 ID는 merchant.id, payload의 settlementAddress가 새 주소다. 반려는 바꿀 것이 없다. */
@Component
internal class SettlementAddressApprovalHandler(private val merchants: MerchantService) : ApprovalActionHandler {
    override val action = ApprovalAction.SETTLEMENT_ADDRESS_CHANGE

    override fun onApproved(request: ApprovalView, approver: AdminPrincipal) {
        merchants.changeSettlementAddress(request.targetId, request.payload.getValue("settlementAddress") as String)
    }

    override fun onRejected(request: ApprovalView, approver: AdminPrincipal) = Unit
}
