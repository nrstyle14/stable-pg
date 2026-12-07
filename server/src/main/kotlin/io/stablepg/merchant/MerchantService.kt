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
}
