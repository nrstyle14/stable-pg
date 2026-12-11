package io.stablepg.ledger

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File
import java.lang.reflect.Modifier

/**
 * 분개를 고치거나 지우는 경로가 없는지 코드와 저장소를 검사한다(LED-02).
 * 원장 패키지의 소스 전체에서 수정·삭제 SQL과 메서드를 찾고, 공개 인터페이스와 저장소의 메서드를 리플렉션으로 확인한다.
 */
class LedgerImmutabilityTest {

    private val sourceDir = File("src/main/kotlin/io/stablepg/ledger")
    private val mutatingName = Regex("^(update|delete|remove|modify|edit|change|correct|erase|purge|truncate|replace|merge|save)", RegexOption.IGNORE_CASE)

    @Test
    fun `TC-LED-03 원장 패키지 소스에 분개를 수정하거나 삭제하는 SQL이 없다`() {
        val sources = sourceDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertThat(sources).isNotEmpty

        val sqlPattern = Regex("""\b(UPDATE\s+\w+\s+SET|DELETE\s+FROM|TRUNCATE\s+|REPLACE\s+INTO|ON\s+DUPLICATE\s+KEY\s+UPDATE|INSERT\s+IGNORE)\b""", RegexOption.IGNORE_CASE)
        val found = sources.flatMap { file ->
            file.readLines().mapIndexedNotNull { i, line -> if (sqlPattern.containsMatchIn(line)) "${file.name}:${i + 1} $line" else null }
        }
        assertThat(found).isEmpty()
    }

    @Test
    fun `TC-LED-03 원장 패키지 소스에 수정·삭제 이름의 함수가 없다`() {
        val funPattern = Regex("""\bfun\s+(?:[\w.<>]+\.)?(\w+)\s*\(""")
        val found = sourceDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { file ->
            funPattern.findAll(file.readText()).map { it.groupValues[1] }.filter { mutatingName.containsMatchIn(it) }.map { "${file.name}: $it" }
        }.toList()
        assertThat(found).isEmpty()
    }

    @Test
    fun `TC-LED-03 원장 서비스와 저장소에 수정·삭제 메서드가 없다`() {
        listOf(LedgerService::class.java, DefaultLedgerService::class.java, LedgerStore::class.java).forEach { type ->
            val names = type.declaredMethods.filter { Modifier.isPublic(it.modifiers) }.map { it.name }
            assertThat(names).describedAs(type.simpleName).noneMatch { mutatingName.containsMatchIn(it) }
        }
        assertThat(LedgerService::class.java.methods.filterNot { it.isSynthetic }.map { it.name }.toSet())
            .`as`("공개 인터페이스는 기록과 조회만 둔다")
            .containsExactlyInAnyOrder("record", "trialBalance", "balance", "count", "merchantPayableNet")
    }

    @Test
    fun `TC-LED-03 원장 저장소는 Spring Data 리포지토리를 상속하지 않는다`() {
        val supertypes = generateSequence<Class<*>>(LedgerStore::class.java) { it.superclass }.toList() +
            LedgerStore::class.java.interfaces.toList()
        assertThat(supertypes.map { it.name }).noneMatch { it.startsWith("org.springframework.data") }
    }

    @Test
    fun `TC-LED-03 기록한 분개 묶음과 행은 바꿀 수 없는 값이다`() {
        listOf(Journal::class.java, JournalLine::class.java, RecordedJournal::class.java).forEach { type ->
            val setters = type.declaredMethods.filter { it.name.startsWith("set") }
            assertThat(setters).describedAs(type.simpleName).isEmpty()
            assertThat(type.declaredFields.filterNot { Modifier.isStatic(it.modifiers) })
                .describedAs(type.simpleName).allMatch { Modifier.isFinal(it.modifiers) }
        }
    }
}
