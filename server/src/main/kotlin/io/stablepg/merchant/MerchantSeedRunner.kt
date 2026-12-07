package io.stablepg.merchant

import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

/**
 * 로컬 개발용 가맹점 시드. `deploy/seed-merchant.sh`가 `--stablepg.seed.merchant-name=...`으로 실행할 때만 동작한다.
 * 키는 실행할 때 새로 만들고, 평문은 로그가 아닌 표준 출력에 한 번만 쓴다.
 */
@Component
@ConditionalOnProperty("stablepg.seed.merchant-name")
internal class MerchantSeedRunner(
    private val merchants: MerchantService,
    private val environment: Environment,
) : ApplicationRunner {

    override fun run(args: ApplicationArguments) {
        val issued = merchants.register(
            NewMerchant(
                name = environment.getRequiredProperty("stablepg.seed.merchant-name"),
                feeRateBps = environment.getProperty("stablepg.seed.fee-rate-bps", Int::class.java, 100),
                settlementAddress = environment.getRequiredProperty("stablepg.seed.settlement-address"),
                webhookUrl = environment.getProperty("stablepg.seed.webhook-url")?.takeIf { it.isNotBlank() },
            ),
        )
        println(
            """
            |
            |== 로컬 개발용 가맹점을 만들었습니다. 아래 키는 다시 볼 수 없으니 지금 보관하세요. ==
            |merchantId     ${issued.merchant.id}
            |apiKey         ${issued.apiKey}
            |signingSecret  ${issued.signingSecret}
            |
            """.trimMargin(),
        )
    }
}
