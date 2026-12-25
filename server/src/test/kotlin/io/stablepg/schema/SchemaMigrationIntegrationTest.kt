package io.stablepg.schema

import io.stablepg.support.IntegrationTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.io.File

/**
 * WP-02 스키마 검증. 마이그레이션을 적용한 스키마가 docs/03-database.md와 일치하는지 확인한다.
 *
 * 1. 테이블 24개, 유일 제약, 인덱스를 DB 설계 8장에서 옮겨 적은 기대값과 비교한다.
 * 2. DB 설계 문서의 DDL을 별도 스키마에 그대로 실행하고, 두 스키마의 컬럼·키·인덱스 정의를 통째로 비교한다.
 */
class SchemaMigrationIntegrationTest : IntegrationTestSupport() {

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private val schema = "test"

    @Test
    fun `마이그레이션 12개가 모두 성공으로 기록된다`() {
        val rows = jdbc.queryForList(
            "SELECT version, success FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank",
        )

        assertThat(rows.map { it["version"] }).containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12")
        assertThat(rows.map { it["success"] }).containsOnly(true)
    }

    @Test
    fun `업무 테이블은 DB 설계의 24개와 정확히 같다`() {
        assertThat(businessTables()).containsExactlyInAnyOrderElementsOf(EXPECTED_TABLES).hasSize(24)
    }

    @Test
    fun `Spring Batch 메타 테이블 9개가 있다`() {
        val tables = jdbc.queryForList(
            "SELECT table_name FROM information_schema.tables WHERE table_schema = ? AND table_name LIKE 'BATCH\\_%'",
            String::class.java, schema,
        )

        assertThat(tables).containsExactlyInAnyOrder(
            "BATCH_JOB_INSTANCE", "BATCH_JOB_EXECUTION", "BATCH_JOB_EXECUTION_PARAMS",
            "BATCH_STEP_EXECUTION", "BATCH_STEP_EXECUTION_CONTEXT", "BATCH_JOB_EXECUTION_CONTEXT",
            "BATCH_STEP_EXECUTION_SEQ", "BATCH_JOB_EXECUTION_SEQ", "BATCH_JOB_SEQ",
        )
    }

    @Test
    fun `기본키가 DB 설계와 같다`() {
        assertThat(indexes(unique = true).filterKeys { it.second == "PRIMARY" }.mapKeys { it.key.first })
            .isEqualTo(EXPECTED_PRIMARY_KEYS)
    }

    @Test
    fun `유일 제약이 DB 설계와 같다`() {
        assertThat(indexes(unique = true).filterKeys { it.second != "PRIMARY" }).isEqualTo(EXPECTED_UNIQUE_KEYS)
    }

    @Test
    fun `인덱스가 DB 설계와 같다`() {
        assertThat(indexes(unique = false)).isEqualTo(EXPECTED_INDEXES)
    }

    @Test
    fun `업무 테이블에 물리 외래키 제약이 없다`() {
        val count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM information_schema.referential_constraints " +
                "WHERE constraint_schema = ? AND table_name NOT LIKE 'BATCH\\_%'",
            Int::class.java, schema,
        )

        assertThat(count).isZero()
    }

    @Test
    fun `마이그레이션 스키마가 DB 설계 문서의 DDL을 그대로 실행한 스키마와 컬럼·키·인덱스까지 같다`() {
        val docJdbc = docSchemaFromDesignDocument()

        val migrated = describe(jdbc, schema)

        assertThat(migrated.filter { it.startsWith("table ") }).hasSize(24)
        assertThat(migrated).isEqualTo(describe(docJdbc, DOC_SCHEMA))
    }

    private fun businessTables(): List<String> = jdbc.queryForList(
        "SELECT table_name FROM information_schema.tables WHERE table_schema = ? " +
            "AND table_name NOT LIKE 'BATCH\\_%' AND table_name <> 'flyway_schema_history'",
        String::class.java, schema,
    )

    /** (테이블, 인덱스 이름) → 컬럼 목록. 업무 테이블만 본다. */
    private fun indexes(unique: Boolean): Map<Pair<String, String>, List<String>> =
        jdbc.queryForList(
            "SELECT table_name AS t, index_name AS i, column_name AS c FROM information_schema.statistics " +
                "WHERE table_schema = ? AND non_unique = ? " +
                "AND table_name NOT LIKE 'BATCH\\_%' AND table_name <> 'flyway_schema_history' " +
                "ORDER BY table_name, index_name, seq_in_index",
            schema, if (unique) 0 else 1,
        ).groupBy({ it["t"] as String to it["i"] as String }, { it["c"] as String })

    /** 업무 테이블의 컬럼 정의와 인덱스 정의를 비교 가능한 문자열 목록으로 만든다. */
    private fun describe(template: JdbcTemplate, schemaName: String): List<String> {
        val filter = "table_schema = ? AND table_name NOT LIKE 'BATCH\\_%' AND table_name <> 'flyway_schema_history'"
        val columns = template.queryForList(
            "SELECT table_name, ordinal_position, column_name, column_type, is_nullable, column_default, extra, " +
                "character_set_name, collation_name FROM information_schema.columns WHERE $filter " +
                "ORDER BY table_name, ordinal_position",
            schemaName,
        ).map { row -> "column " + row.values.joinToString("|") }
        val indexes = template.queryForList(
            "SELECT table_name, index_name, non_unique, seq_in_index, column_name, index_type " +
                "FROM information_schema.statistics WHERE $filter ORDER BY table_name, index_name, seq_in_index",
            schemaName,
        ).map { row -> "index " + row.values.joinToString("|") }
        val tables = template.queryForList(
            "SELECT table_name, engine, table_collation FROM information_schema.tables WHERE $filter ORDER BY table_name",
            schemaName,
        ).map { row -> "table " + row.values.joinToString("|") }
        return tables + columns + indexes
    }

    /** docs/03-database.md 8장의 DDL을 별도 스키마에 그대로 실행한다. */
    private fun docSchemaFromDesignDocument(): JdbcTemplate {
        val doc = File("../docs/03-database.md").readText()
        val ddl = Regex("^### 8\\.\\d .*?\\n\\n```sql\\n(.*?)\\n```", setOf(RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL))
            .findAll(doc).map { it.groupValues[1] }.toList()
        assertThat(ddl).hasSize(5)

        val root = SingleConnectionDataSource(mysql.jdbcUrl, "root", mysql.password, true)
        JdbcTemplate(root).apply {
            execute("DROP DATABASE IF EXISTS $DOC_SCHEMA")
            execute("CREATE DATABASE $DOC_SCHEMA")
            execute("USE $DOC_SCHEMA")
            ddl.flatMap { it.split(";") }.map { it.trim() }.filter { it.isNotEmpty() }.forEach { execute(it) }
        }
        return JdbcTemplate(root)
    }

    companion object {
        private const val DOC_SCHEMA = "doc_schema"

        val EXPECTED_TABLES = listOf(
            "merchant", "payment", "payment_status_history", "refund",
            "chain_transfer", "sweep", "withdrawal", "withdrawal_tx", "scanned_block", "scan_cursor", "wallet_nonce",
            "ledger_txn", "ledger_entry", "settlement", "settlement_item",
            "recon_run", "recon_mismatch",
            "outbox_event", "processed_event", "webhook_delivery", "daily_merchant_stat",
            "admin_user", "approval_request", "audit_log",
        )

        private val ID = listOf("id")

        val EXPECTED_PRIMARY_KEYS: Map<String, List<String>> = EXPECTED_TABLES.associateWith { ID } + mapOf(
            "scanned_block" to listOf("block_number"),
            "scan_cursor" to listOf("chain_id"),
            "wallet_nonce" to listOf("wallet_address"),
            "processed_event" to listOf("consumer_group", "event_id"),
            "daily_merchant_stat" to listOf("stat_date", "merchant_id"),
        )

        val EXPECTED_UNIQUE_KEYS: Map<Pair<String, String>, List<String>> = mapOf(
            ("merchant" to "uk_merchant_api_key") to listOf("api_key_hash"),
            ("payment" to "uk_payment_key") to listOf("payment_key"),
            ("payment" to "uk_payment_idem") to listOf("merchant_id", "idempotency_key"),
            ("payment" to "uk_payment_order") to listOf("merchant_id", "order_no"),
            ("payment" to "uk_payment_address") to listOf("deposit_address"),
            ("payment" to "uk_payment_derivation") to listOf("derivation_index"),
            ("refund" to "uk_refund_key") to listOf("refund_key"),
            ("refund" to "uk_refund_idem") to listOf("merchant_id", "idempotency_key"),
            ("chain_transfer" to "uk_transfer_log") to listOf("tx_hash", "log_index"),
            ("withdrawal" to "uk_withdrawal_source") to listOf("source_type", "source_id"),
            ("withdrawal_tx" to "uk_withdrawal_tx_hash") to listOf("tx_hash"),
            ("ledger_txn" to "uk_ledger_txn") to listOf("txn_type", "ref_type", "ref_id", "attempt"),
            ("settlement" to "uk_settlement") to listOf("merchant_id", "settle_date"),
            ("settlement_item" to "uk_item") to listOf("item_type", "item_id"),
            ("recon_mismatch" to "uk_mismatch") to listOf("type", "dedup_key"),
            ("outbox_event" to "uk_outbox_event") to listOf("event_id"),
            ("webhook_delivery" to "uk_webhook") to listOf("merchant_id", "event_id"),
            ("admin_user" to "uk_admin_login") to listOf("login_id"),
            ("approval_request" to "uk_approval_pending") to listOf("pending_key"),
        )

        val EXPECTED_INDEXES: Map<Pair<String, String>, List<String>> = mapOf(
            ("payment" to "ix_payment_expire") to listOf("status", "expires_at"),
            ("payment" to "ix_payment_settle") to listOf("merchant_id", "approved_at"),
            ("payment" to "ix_payment_search") to listOf("merchant_id", "created_at"),
            ("payment_status_history" to "ix_history_payment") to listOf("payment_id", "id"),
            ("refund" to "ix_refund_payment") to listOf("payment_id"),
            ("refund" to "ix_refund_settle") to listOf("merchant_id", "completed_at"),
            ("refund" to "ix_refund_status") to listOf("status", "created_at"),
            ("refund" to "ix_refund_control") to listOf("merchant_id", "created_at"),
            ("chain_transfer" to "ix_transfer_to") to listOf("to_address"),
            ("chain_transfer" to "ix_transfer_confirm") to listOf("status", "block_number"),
            ("chain_transfer" to "ix_transfer_payment") to listOf("payment_id"),
            ("sweep" to "ix_sweep_payment") to listOf("payment_id"),
            ("sweep" to "ix_sweep_address") to listOf("deposit_address"),
            ("sweep" to "ix_sweep_status") to listOf("status"),
            ("withdrawal" to "ix_withdrawal_status") to listOf("status"),
            ("withdrawal" to "ix_withdrawal_tx") to listOf("tx_hash"),
            ("withdrawal_tx" to "ix_withdrawal_tx_withdrawal") to listOf("withdrawal_id"),
            ("ledger_txn" to "ix_ledger_ref") to listOf("ref_type", "ref_id"),
            ("ledger_entry" to "ix_entry_txn") to listOf("txn_id"),
            ("ledger_entry" to "ix_entry_account") to listOf("account_code", "merchant_id", "created_at"),
            ("settlement" to "ix_settlement_date") to listOf("settle_date", "status"),
            ("settlement" to "ix_settlement_status") to listOf("status"),
            ("settlement_item" to "ix_item_settlement") to listOf("settlement_id"),
            ("recon_run" to "ix_recon_date") to listOf("recon_date"),
            ("recon_mismatch" to "ix_mismatch_queue") to listOf("status", "type", "created_at"),
            ("recon_mismatch" to "ix_mismatch_merchant") to listOf("merchant_id", "status"),
            ("recon_mismatch" to "ix_mismatch_payment") to listOf("payment_id"),
            ("recon_mismatch" to "ix_mismatch_run") to listOf("recon_run_id"),
            ("outbox_event" to "ix_outbox_relay") to listOf("published_at", "id"),
            ("webhook_delivery" to "ix_webhook_retry") to listOf("status", "next_retry_at"),
            ("approval_request" to "ix_approval_queue") to listOf("status", "created_at"),
            ("approval_request" to "ix_approval_target") to listOf("target_type", "target_id"),
            ("audit_log" to "ix_audit_target") to listOf("target_type", "target_id"),
            ("audit_log" to "ix_audit_actor") to listOf("actor_id", "created_at"),
        )
    }
}
