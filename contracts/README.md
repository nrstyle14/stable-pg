# contracts

| 파일 | 용도 |
| --- | --- |
| `src/SweepDelegate.sol` | EIP-7702 수집 컨트랙트(설계 8.4). 수탁 지갑과 릴레이어 주소를 생성자 인자로 받아 바이트코드에 고정한다. 릴레이어만 `sweep(token)`을 부를 수 있고, 토큰 잔액 전부를 수탁 지갑으로만 보낸다. |
| `src/TestToken.sol` | 로컬 EVM 노드 테스트 전용 ERC-20. 누구나 발행할 수 있다. 테스트 밖에 배포하지 않는다. |
| `test/SweepDelegate.t.sol` | 수집 컨트랙트 테스트(TC-CHN-11). forge-std 없이 cheatcode로 위임을 붙여 확인한다. |

서버 체인 테스트는 컴파일한 바이트코드 `server/src/test/resources/chain/TestToken.bin`, `SweepDelegate.bin`을 배포해 쓴다.
`SweepDelegate.bin`은 생성자 인자를 붙이지 않은 바이트코드다. 테스트가 수탁 지갑과 릴레이어 주소를 붙여 배포한다.
기본 빌드가 solc에 의존하지 않도록 바이트코드를 저장소에 둔다. 컴파일 설정(solc 0.8.28, 최적화 200회)은 `foundry.toml`에 있다.
소스를 고치면 이 폴더에서 테스트를 돌리고 바이트코드를 다시 만든다.

```bash
forge test
```

```bash
for c in TestToken SweepDelegate; do jq -r '.bytecode.object' out/$c.sol/$c.json | sed 's/^0x//' > ../server/src/test/resources/chain/$c.bin; done
```
