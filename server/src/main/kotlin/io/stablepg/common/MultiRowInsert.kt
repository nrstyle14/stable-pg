package io.stablepg.common

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.GeneratedKeyHolder
import java.sql.Statement

private const val ROWS_PER_STATEMENT = 1000

/**
 * 여러 행을 INSERT ... VALUES (...), (...) 문으로 넣고 생성된 id를 행 순서대로 돌려준다.
 * 행 수가 정해진 다중 행 삽입은 InnoDB가 연속된 AUTO_INCREMENT 값을 주므로 순서가 보장된다.
 * 테이블과 컬럼 이름은 코드에 적은 상수만 넘긴다.
 */
internal fun JdbcTemplate.insertRows(table: String, columns: String, rows: List<List<Any?>>): List<Long> =
    rows.chunked(ROWS_PER_STATEMENT).flatMap { part ->
        val row = part.first().joinToString(",", "(", ")") { "?" }
        val sql = "INSERT INTO $table ($columns) VALUES " + part.joinToString(",") { row }
        val keys = GeneratedKeyHolder()
        update({ c ->
            c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS).apply {
                var i = 1
                part.forEach { values -> values.forEach { setObject(i++, it) } }
            }
        }, keys)
        keys.keyList.map { (it.values.first() as Number).toLong() }
            .also { check(it.size == part.size) { "$table 에 ${part.size}행을 넣었지만 id는 ${it.size}개입니다" } }
    }
