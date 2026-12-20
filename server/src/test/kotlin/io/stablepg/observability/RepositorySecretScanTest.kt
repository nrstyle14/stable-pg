package io.stablepg.observability

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

/**
 * TC-NFR-11의 저장소 검색. git이 관리하거나 새로 추가될 파일(.gitignore 제외)에서 키 형식의 문자열을 찾는다.
 * 실행 로그는 ObservabilityChainTest가 그 실행에서 쓴 실제 비밀값으로 확인한다.
 */
class RepositorySecretScanTest {

    private val root = File("..").canonicalFile

    /** 64자리 16진수지만 비밀이 아닌 공개 상수. */
    private val publicHashes = setOf(
        "ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef", // keccak256("Transfer(address,address,uint256)")
    )

    private val patterns = mapOf(
        "32바이트 16진수(개인키·시드)" to Regex("(?<![0-9a-zA-Z])(?:0x)?([0-9a-fA-F]{64})(?![0-9a-zA-Z])"),
        "확장 개인키" to Regex("[xt]prv([1-9A-HJ-NP-Za-km-z]{80,})"),
        "API 키·서명 비밀키" to Regex("(?:spk|sps)_([A-Za-z0-9_-]{43})"),
        "RPC 키가 든 주소" to Regex("(?:alchemy\\.com/v2|infura\\.io/v3)/([A-Za-z0-9_-]{16,})"),
        "PEM 개인키" to Regex("BEGIN ([A-Z ]*PRIVATE KEY)"),
    )

    @Test
    fun `TC-NFR-11 저장소 파일에 개인키, 시드, API 키 형식의 문자열이 없다`() {
        val files = trackedFiles()
        assertThat(files.map { it.relativeTo(root).path }).contains("README.md", ".env.example").doesNotContain(".env")

        val found = files.flatMap { file ->
            file.readText(Charsets.ISO_8859_1).lineSequence().flatMapIndexed { i, line ->
                // 값은 출력하지 않고 위치만 알린다.
                patterns.filter { (_, p) -> p.findAll(line).any { it.groupValues[1].lowercase() !in publicHashes } }
                    .keys.map { "${file.relativeTo(root)}:${i + 1} $it" }
            }
        }
        assertThat(found).isEmpty()
    }

    @Test
    fun `TC-NFR-11 검색 규칙이 키 형식의 문자열을 실제로 찾는다`() {
        val samples = listOf("KEY=0x" + "a1".repeat(32), "xprv" + "9".repeat(90), "spk_" + "A".repeat(43), "https://x.g.alchemy.com/v2/" + "k".repeat(32), "BEGIN " + "EC PRIVATE KEY")
        samples.forEach { s -> assertThat(patterns.values.any { it.containsMatchIn(s) }).describedAs(s.take(8)).isTrue() }
    }

    private fun trackedFiles(): List<File> {
        val process = ProcessBuilder("git", "ls-files", "-z", "--cached", "--others", "--exclude-standard").directory(root).redirectErrorStream(true).start()
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        check(process.waitFor() == 0) { "git ls-files 실패: $output" }
        return output.split('\u0000').filter { it.isNotEmpty() }.map { File(root, it) }.filter { it.isFile }
    }
}
