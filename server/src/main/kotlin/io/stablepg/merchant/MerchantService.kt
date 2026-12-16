package io.stablepg.merchant

/** 다른 패키지에 내보내는 가맹점 정보. API 키 해시와 서명 비밀키는 담지 않는다. */
data class MerchantView(
    val id: Long,
    val name: String,
    val feeRateBps: Int,
    val settlementAddress: String,
    val apiKeyPrefix: String,
    val webhookUrl: String?,
    val settlementHold: Boolean,
)

/** 가맹점 등록 입력. 정산 지갑 주소는 소문자로 정규화해 저장한다. */
data class NewMerchant(
    val name: String,
    val feeRateBps: Int,
    val settlementAddress: String,
    val webhookUrl: String? = null,
)

/**
 * 발급한 평문 자격 증명. 발급 응답에서 한 번만 보여 주고 저장하지 않는다.
 * toString은 값을 가린다.
 */
class IssuedCredentials(
    val merchant: MerchantView,
    val apiKey: String,
    val signingSecret: String,
) {
    override fun toString(): String = "IssuedCredentials(merchantId=${merchant.id}, apiKey=****, signingSecret=****)"
}

/** 재발급한 평문 API 키. 재발급 응답에서 한 번만 보여 준다. */
class IssuedApiKey(val merchantId: Long, val apiKeyPrefix: String, val apiKey: String) {
    override fun toString(): String = "IssuedApiKey(merchantId=$merchantId, apiKeyPrefix=$apiKeyPrefix, apiKey=****)"
}

/** 가맹점 패키지의 공개 서비스 인터페이스. */
interface MerchantService {

    /** 가맹점을 등록하고 API 키와 서명 비밀키를 발급한다. */
    fun register(request: NewMerchant): IssuedCredentials

    /** API 키를 새로 발급한다. 이전 키는 바로 쓸 수 없게 된다. 서명 비밀키는 그대로다. */
    fun rotateApiKey(merchantId: Long): IssuedApiKey

    fun findById(merchantId: Long): MerchantView?

    /**
     * 가맹점 행을 호출자의 트랜잭션이 끝날 때까지 잠근다. 같은 가맹점의 작업을 한 건씩 처리해야 할 때 쓴다.
     * 잠근 뒤의 조회가 먼저 커밋된 작업을 보도록 트랜잭션의 첫 문장으로 부른다.
     */
    fun lock(merchantId: Long)

    /** 가맹점 목록을 ID 순으로 afterId 다음부터 limit건(ADM-09). */
    fun list(afterId: Long, limit: Int): List<MerchantView>

    /**
     * 수수료율과 웹훅 주소를 바꾼다(ADM-09). null인 항목은 그대로 두고, 웹훅 주소가 빈 문자열이면 지운다.
     * 수수료율은 이후 승인되는 결제부터 적용된다.
     */
    fun update(merchantId: Long, feeRateBps: Int?, webhookUrl: String?): MerchantView

    /** 정산 보류 플래그(STL-08). 켜면 이후 정산이 HELD가 된다. */
    fun setSettlementHold(merchantId: Long, hold: Boolean): MerchantView

    /** 정산 지갑을 바꾼다. 승인된 변경 요청만 부른다(ADM-09). 이후 확정되는 정산부터 새 주소로 지급한다. */
    fun changeSettlementAddress(merchantId: Long, address: String): MerchantView

    /** 웹훅 서명(설계 6.3). 가맹점의 서명 비밀키로 HMAC-SHA256(timestamp + body)을 계산한다. 비밀키는 패키지 밖으로 내보내지 않는다. */
    fun signWebhook(merchantId: Long, timestamp: String, body: ByteArray): ByteArray
}
