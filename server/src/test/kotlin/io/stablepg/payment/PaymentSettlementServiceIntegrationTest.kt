package io.stablepg.payment

import io.stablepg.ledger.LedgerService
import io.stablepg.merchant.MerchantService
import io.stablepg.support.IntegrationTestSupport
import io.stablepg.support.SettlementFixtures
import io.stablepg.support.SettlementFixtures.Companion.freshDates
import io.stablepg.support.SettlementFixtures.Companion.kst
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.time.LocalTime

/** 정산과 대사가 쓰는 승인 결제 조회(설계 9.4). 가맹점 범위, 기간, 페이지 경계를 본다. */
class PaymentSettlementServiceIntegrationTest : IntegrationTestSupport() {

    @Autowired lateinit var payments: PaymentSettlementService
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    private lateinit var fx: SettlementFixtures

    @BeforeEach
    fun setUp() {
        fx = SettlementFixtures(jdbc, ledger, merchants, transactionManager)
    }

    @Test
    fun `STL-01 여러 가맹점의 승인 결제를 ID 순서로 나눠 읽으면 범위와 기간 안의 결제가 빠짐없이 한 번씩 나온다`() {
        val (before, date) = freshDates(2)
        val ids = List(5) { fx.merchant(feeBps = 100) }
        val (from, to) = kst(date, LocalTime.MIN) to kst(date.plusDays(1), LocalTime.MIN)
        // 가맹점 순서와 결제 ID 순서가 어긋나게 번갈아 넣는다. ids[2]는 전날에만, ids[4]는 범위 밖이다.
        val expected = (1..3).flatMap { round ->
            listOf(ids[3], ids[0], ids[1]).flatMap { fx.approvedMany(it, List(3) { i -> 1_000_000L * (round + i) }, kst(date, LocalTime.of(round, 0))) }
        } + fx.approved(ids[1], 7_000_000, from)
        listOf(ids[0], ids[2]).forEach { fx.approved(it, 5_000_000, kst(before)) }
        fx.approved(ids[0], 5_000_000, to)
        fx.approved(ids[4], 5_000_000, kst(date))

        val read = mutableListOf<SettlementPayment>()
        while (true) {
            val page = payments.findApproved(ids[0], ids[3], from, to, read.lastOrNull()?.id ?: 0, 4)
            read += page
            if (page.size < 4) break
        }

        assertThat(read).containsExactlyElementsOf(expected.map { SettlementPayment(it.id, it.merchantId, it.amount, it.fee) }.sortedBy { it.id })
        assertThat(payments.merchantsWithApprovals(from, to)).containsExactlyInAnyOrder(ids[0], ids[1], ids[3], ids[4])
    }

    @Test
    fun `STL-01 결제가 없는 가맹점 범위를 읽으면 빈 목록이다`() {
        val (date) = freshDates()
        val m = fx.merchant(feeBps = 100)
        assertThat(payments.findApproved(m, m, kst(date, LocalTime.MIN), kst(date.plusDays(1), LocalTime.MIN), 0, 10)).isEmpty()
        assertThat(payments.findApproved(1, 0, kst(date, LocalTime.MIN), kst(date.plusDays(1), LocalTime.MIN), 0, 10)).isEmpty()
    }
}
