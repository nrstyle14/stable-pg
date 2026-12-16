package io.stablepg.merchant

import org.springframework.data.domain.PageRequest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Service
internal class DefaultMerchantService(
    private val merchants: MerchantRepository,
    private val cipher: SigningSecretCipher,
    private val clock: Clock,
    private val webhookUrls: WebhookUrlPolicy,
) : MerchantService {

    @Transactional
    override fun register(request: NewMerchant): IssuedCredentials {
        require(request.name.isNotBlank() && request.name.length <= 100) { "가맹점 이름은 1~100자여야 합니다" }
        require(request.feeRateBps in 0..10_000) { "수수료율은 0~10000bps여야 합니다: ${request.feeRateBps}" }
        require(ADDRESS.matches(request.settlementAddress)) { "정산 지갑 주소 형식이 올바르지 않습니다: ${request.settlementAddress}" }
        request.webhookUrl?.let(::checkWebhookUrl)

        val apiKey = ApiCredentials.newApiKey()
        val signingSecret = ApiCredentials.newSigningSecret()
        val now = now()
        val merchant = merchants.save(
            Merchant(
                name = request.name,
                feeRateBps = request.feeRateBps,
                settlementAddress = request.settlementAddress.lowercase(),
                apiKeyPrefix = ApiCredentials.displayPrefix(apiKey),
                apiKeyHash = ApiCredentials.hash(apiKey),
                signingSecret = cipher.encrypt(signingSecret.toByteArray(Charsets.UTF_8)),
                webhookUrl = request.webhookUrl,
                settlementHold = false,
                createdAt = now,
                updatedAt = now,
            ),
        )
        return IssuedCredentials(merchant.toView(), apiKey, signingSecret)
    }

    @Transactional
    override fun rotateApiKey(merchantId: Long): IssuedApiKey {
        val merchant = merchants.findByIdOrNull(merchantId)
            ?: throw IllegalArgumentException("가맹점이 없습니다: $merchantId")
        val apiKey = ApiCredentials.newApiKey()
        merchant.replaceApiKey(ApiCredentials.displayPrefix(apiKey), ApiCredentials.hash(apiKey), now())
        return IssuedApiKey(merchantId, merchant.apiKeyPrefix, apiKey)
    }

    @Transactional(readOnly = true)
    override fun findById(merchantId: Long): MerchantView? = merchants.findByIdOrNull(merchantId)?.toView()

    @Transactional(propagation = Propagation.MANDATORY)
    override fun lock(merchantId: Long) {
        merchants.lockById(merchantId) ?: throw IllegalArgumentException("가맹점이 없습니다: $merchantId")
    }

    @Transactional(readOnly = true)
    override fun list(afterId: Long, limit: Int): List<MerchantView> =
        merchants.findAllByIdGreaterThanOrderByIdAsc(afterId, PageRequest.of(0, limit)).map { it.toView() }

    @Transactional
    override fun update(merchantId: Long, feeRateBps: Int?, webhookUrl: String?): MerchantView {
        val merchant = load(merchantId)
        feeRateBps?.let {
            require(it in 0..10_000) { "수수료율은 0~10000bps여야 합니다: $it" }
            merchant.feeRateBps = it
        }
        webhookUrl?.let {
            merchant.webhookUrl = it.ifBlank { null }?.also(::checkWebhookUrl)
        }
        merchant.updatedAt = now()
        return merchant.toView()
    }

    @Transactional
    override fun setSettlementHold(merchantId: Long, hold: Boolean): MerchantView {
        val merchant = load(merchantId)
        merchant.settlementHold = hold
        merchant.updatedAt = now()
        return merchant.toView()
    }

    @Transactional
    override fun changeSettlementAddress(merchantId: Long, address: String): MerchantView {
        require(ADDRESS.matches(address)) { "정산 지갑 주소 형식이 올바르지 않습니다: $address" }
        val merchant = load(merchantId)
        merchant.settlementAddress = address.lowercase()
        merchant.updatedAt = now()
        return merchant.toView()
    }

    @Transactional(readOnly = true)
    override fun signWebhook(merchantId: Long, timestamp: String, body: ByteArray): ByteArray =
        Mac.getInstance(HMAC).run {
            init(SecretKeySpec(cipher.decrypt(load(merchantId).signingSecret), HMAC))
            update(timestamp.toByteArray(Charsets.UTF_8))
            doFinal(body)
        }

    private fun checkWebhookUrl(url: String) {
        webhookUrls.problem(url)?.let { throw IllegalArgumentException("웹훅 URL을 쓸 수 없습니다: $it") }
    }

    private fun load(merchantId: Long): Merchant =
        merchants.findByIdOrNull(merchantId) ?: throw IllegalArgumentException("가맹점이 없습니다: $merchantId")

    /** 요청 서명 검증에 쓴다. API 키로 가맹점을 찾고 서명 비밀키를 복호화해 돌려준다. 패키지 밖에 공개하지 않는다. */
    @Transactional(readOnly = true)
    fun findSigningKey(apiKey: String): Pair<MerchantView, ByteArray>? {
        val merchant = merchants.findByApiKeyHash(ApiCredentials.hash(apiKey)) ?: return null
        return merchant.toView() to cipher.decrypt(merchant.signingSecret)
    }

    private fun now(): Instant = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)

    private companion object {
        const val HMAC = "HmacSHA256"
        val ADDRESS = Regex("^0x[0-9a-fA-F]{40}$")
    }
}
