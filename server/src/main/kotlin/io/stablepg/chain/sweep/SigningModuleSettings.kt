package io.stablepg.chain.sweep

/**
 * 서명 모듈(설계 8.3, CHN-13)이 읽는 설정의 이름. 시드는 서명 모듈만 읽으므로 이름도 여기에만 둔다.
 * 공통 설정 점검은 기동 시 이 목록의 값이 비었는지만 확인한다. 값을 읽어 쓰는 곳은 [SeedDelegationSigner]뿐이다.
 */
object SigningModuleSettings {
    val REQUIRED_ENV: List<String> = listOf("DEPOSIT_SEED")
}
