# contracts

| 파일 | 용도 |
| --- | --- |
| `src/TestToken.sol` | 로컬 EVM 노드 테스트 전용 ERC-20. 누구나 발행할 수 있다. 테스트 밖에 배포하지 않는다. |

서버 체인 테스트는 `TestToken.sol`을 컴파일한 바이트코드 `server/src/test/resources/chain/TestToken.bin`을 배포해 쓴다.
기본 빌드가 solc에 의존하지 않도록 바이트코드를 저장소에 둔다. 소스를 고치면 다음으로 다시 만든다.

```bash
forge build --use 0.8.28 --optimize --optimizer-runs 200
jq -r '.bytecode.object' out/TestToken.sol/TestToken.json | sed 's/^0x//' > ../server/src/test/resources/chain/TestToken.bin
```
