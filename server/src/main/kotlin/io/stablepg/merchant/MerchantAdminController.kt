package io.stablepg.merchant

import io.stablepg.admin.AdminAccess
import io.stablepg.admin.AdminPage
import io.stablepg.admin.AdminPaging
import io.stablepg.admin.AdminPrincipal
import io.stablepg.admin.AdminRole
import io.stablepg.admin.ApprovalAction
import io.stablepg.admin.ApprovalService
import io.stablepg.admin.AuditLogService
import io.stablepg.admin.AuditTarget
import io.stablepg.chain.withdrawal.InvalidWithdrawalAddressException
import io.stablepg.chain.withdrawal.WithdrawalService
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** 백오피스에 보이는 가맹점. API 키는 앞자리만, 서명 비밀키는 보이지 않는다. */
data class AdminMerchant(
    val id: Long,
    val name: String,
    val feeRateBps: Int,
    val settlementAddress: String,
    val apiKeyPrefix: String,
    val webhookUrl: String?,
    val settlementHold: Boolean,
) {
    companion object {
        fun of(m: MerchantView) = AdminMerchant(m.id, m.name, m.feeRateBps, m.settlementAddress, m.apiKeyPrefix, m.webhookUrl, m.settlementHold)
    }
}

/** PATCH 본문. 보낸 항목만 바꾼다. webhookUrl을 빈 문자열로 보내면 지운다. */
data class UpdateMerchantRequest(val feeRateBps: Int?, val webhookUrl: String?)

data class SettlementAddressRequest(val settlementAddress: String?)

data class SettlementAddressRequested(val approvalId: Long, val status: String = "PENDING")

/** API 키 재발급 응답. 평문 키는 이 응답에서만 한 번 보인다(NFR-13). */
data class RotatedApiKey(val merchantId: Long, val apiKeyPrefix: String, val apiKey: String)

/** 가맹점 관리 변경(ADM-09). 변경과 감사 로그를 한 트랜잭션에 넣는다. 감사 로그에는 API 키 평문과 서명 비밀키를 넣지 않는다. */
@Service
internal class MerchantAdminService(
    private val merchants: MerchantService,
    private val approvals: ApprovalService,
    private val withdrawals: WithdrawalService,
    private val audit: AuditLogService,
    private val webhookUrls: WebhookUrlPolicy,
) {

    @Transactional
    fun update(merchantId: Long, request: UpdateMerchantRequest, admin: AdminPrincipal): AdminMerchant {
        if (request.feeRateBps == null && request.webhookUrl == null) throw AdminPaging.invalid("feeRateBps나 webhookUrl 중 하나는 보내야 합니다.")
        if (request.feeRateBps != null && request.feeRateBps !in 0..10_000) throw AdminPaging.invalid("feeRateBps: 0~10000이어야 합니다.")
        request.webhookUrl?.ifBlank { null }?.let(webhookUrls::problem)?.let { throw AdminPaging.invalid("webhookUrl: $it.") }
        val before = load(merchantId)
        val after = merchants.update(merchantId, request.feeRateBps, request.webhookUrl)
        audit.record(
            admin, "MERCHANT_UPDATE", AuditTarget.MERCHANT, merchantId,
            mapOf("feeRateBps" to before.feeRateBps, "webhookUrl" to before.webhookUrl),
            mapOf("feeRateBps" to after.feeRateBps, "webhookUrl" to after.webhookUrl),
        )
        return AdminMerchant.of(after)
    }

    /** 정산 지갑 변경 요청. 주소는 요청 때 검사한다. 승인되면 [SettlementAddressApprovalHandler]가 바꾼다. */
    @Transactional
    fun requestSettlementAddress(merchantId: Long, request: SettlementAddressRequest, admin: AdminPrincipal): SettlementAddressRequested {
        val address = request.settlementAddress?.takeIf { ADDRESS.matches(it) }
            ?: throw AdminPaging.invalid("settlementAddress: 0x로 시작하는 40자리 16진수 주소여야 합니다.")
        val normalized = try {
            withdrawals.checkDestination(address)
        } catch (e: InvalidWithdrawalAddressException) {
            throw AdminPaging.invalid("settlementAddress: 출금 받는 주소로 쓸 수 없습니다.")
        }
        val before = load(merchantId)
        if (before.settlementAddress == normalized) throw AdminPaging.invalid("settlementAddress: 지금 주소와 같습니다.")
        val approvalId = approvals.request(
            ApprovalAction.SETTLEMENT_ADDRESS_CHANGE, merchantId,
            mapOf("settlementAddress" to normalized, "previousAddress" to before.settlementAddress),
            admin.id,
        )
        audit.record(
            admin, "MERCHANT_SETTLEMENT_ADDRESS_REQUEST", AuditTarget.MERCHANT, merchantId,
            mapOf("settlementAddress" to before.settlementAddress),
            mapOf("requestedAddress" to normalized, "approvalId" to approvalId),
        )
        return SettlementAddressRequested(approvalId)
    }

    @Transactional
    fun rotateApiKey(merchantId: Long, admin: AdminPrincipal): RotatedApiKey {
        val before = load(merchantId)
        val issued = merchants.rotateApiKey(merchantId)
        audit.record(
            admin, "MERCHANT_API_KEY_ROTATE", AuditTarget.MERCHANT, merchantId,
            mapOf("apiKeyPrefix" to before.apiKeyPrefix), mapOf("apiKeyPrefix" to issued.apiKeyPrefix),
        )
        return RotatedApiKey(merchantId, issued.apiKeyPrefix, issued.apiKey)
    }

    private fun load(merchantId: Long): MerchantView = merchants.findById(merchantId) ?: throw AdminPaging.notFound("가맹점을 찾을 수 없습니다.")

    companion object {
        private val ADDRESS = Regex("^0x[0-9a-fA-F]{40}$")
    }
}

@RestController
@AdminAccess(AdminRole.OPERATOR)
internal class MerchantAdminController(
    private val merchants: MerchantService,
    private val admin: MerchantAdminService,
) {

    @GetMapping("/admin/v1/merchants")
    fun list(@RequestParam(required = false) cursor: String?, @RequestParam(required = false) limit: Int?): AdminPage<AdminMerchant> {
        val size = AdminPaging.limit(limit)
        val page = AdminPaging.page(merchants.list(AdminPaging.idCursor(cursor) ?: 0, size + 1), size) { it.id.toString() }
        return AdminPage(page.items.map(AdminMerchant::of), page.nextCursor)
    }

    @PatchMapping("/admin/v1/merchants/{id}")
    fun update(principal: AdminPrincipal, @PathVariable id: Long, @RequestBody request: UpdateMerchantRequest): AdminMerchant =
        admin.update(id, request, principal)

    @PostMapping("/admin/v1/merchants/{id}/settlement-address")
    fun settlementAddress(principal: AdminPrincipal, @PathVariable id: Long, @RequestBody request: SettlementAddressRequest): SettlementAddressRequested =
        admin.requestSettlementAddress(id, request, principal)

    @PostMapping("/admin/v1/merchants/{id}/api-keys/rotate")
    fun rotate(principal: AdminPrincipal, @PathVariable id: Long): RotatedApiKey = admin.rotateApiKey(id, principal)
}
