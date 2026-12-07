package io.stablepg.payment

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

/**
 * TC-CHN-09. 결제 API 경로의 코드가 시드나 개인키 설정을 참조하지 않는지 소스를 검사한다.
 * 시드 설정 이름은 서명 모듈(chain/sweep)에만 있어야 한다.
 */
class SecretReferenceTest {

    private val mainKotlin = File("src/main/kotlin/io/stablepg")
    private val mainResources = File("src/main/resources")
    private val signingModule = File(mainKotlin, "chain/sweep")

    /** 결제 API 요청이 지나는 패키지. */
    private val paymentApiPath = listOf("payment", "merchant", "refund", "ledger", "chain/address").map { File(mainKotlin, it) }

    private val seedPatterns = listOf(Regex("DEPOSIT_SEED"), Regex("""deposit[.\-_]?seed""", RegexOption.IGNORE_CASE))
    private val keyPatterns = listOf(
        Regex("VAULT_PRIVATE_KEY"),
        Regex("RELAYER_PRIVATE_KEY"),
        Regex("""private[.\-_]?key""", RegexOption.IGNORE_CASE),
    )

    @Test
    fun `TC-CHN-09 서명 모듈 밖의 코드와 설정에서 DEPOSIT_SEED를 참조하지 않는다`() {
        val files = sources(mainKotlin) + sources(mainResources)
        val outside = files.filterNot { it.canonicalPath.startsWith(signingModule.canonicalPath + File.separator) }
        assertThat(outside).isNotEmpty

        assertThat(matches(outside, seedPatterns)).isEmpty()
        assertThat(matches(sources(signingModule), seedPatterns)).describedAs("서명 모듈에는 시드 설정 이름이 있다").isNotEmpty()
    }

    @Test
    fun `TC-CHN-09 결제 API 경로의 코드는 시드와 개인키 설정, 서명 모듈을 참조하지 않는다`() {
        val files = paymentApiPath.flatMap(::sources)
        assertThat(files).isNotEmpty

        assertThat(matches(files, seedPatterns + keyPatterns)).isEmpty()
        assertThat(matches(files, listOf(Regex("""io\.stablepg\.chain\.sweep""")))).isEmpty()
    }

    private fun sources(dir: File): List<File> =
        dir.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "yml", "yaml", "properties", "factories") }.toList()

    private fun matches(files: List<File>, patterns: List<Regex>): List<String> = files.flatMap { file ->
        file.readLines().mapIndexedNotNull { i, line ->
            if (patterns.any { it.containsMatchIn(line) }) "${file.path}:${i + 1}: ${line.trim()}" else null
        }
    }
}
