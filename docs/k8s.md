# Kubernetes 배포와 로컬 클러스터 검증

요구사항 NFR-19(Kubernetes 매니페스트 제공, 로컬 클러스터에서 실행 검증)의 절차다. 매니페스트는 `deploy/k8s/`에 있다. 로컬 검증과 테스트넷 실행을 위한 구성이며, 운영 환경용 설정(고가용성, 백업, 외부 공개, 키 관리)은 다루지 않는다.

## 1. 구성

| 파일 | 내용 |
| --- | --- |
| `base/` | 애플리케이션, 백오피스 화면, MySQL, Kafka, 네트워크 정책 |
| `local/` | `base`에 로컬 EVM 노드(anvil)를 더한 검증용 구성 |
| `kind.yaml` | 로컬 클러스터 정의(Kubernetes 1.36.4) |
| `configure.sh` | `.env`에서 ConfigMap과 Secret을 만든다 |
| `load-images.sh` | 이미지를 만들어 kind 클러스터에 넣는다 |
| `seed-merchant.sh`, `seed-admin.sh` | 클러스터에 가맹점과 백오피스 계정을 만든다 |
| `e2e.sh` | 새 클러스터에서 종단 흐름을 실행하고 결과를 확인한다 |

```mermaid
flowchart LR
    user[사용자<br/>port-forward]
    subgraph ns[네임스페이스 stablepg]
        web[admin-web<br/>nginx]
        app[app<br/>StatefulSet, 복제 1]
        mysql[(mysql)]
        kafka[[kafka]]
    end
    ext[RPC, 웹훅<br/>공인 IPv4]

    user --> web
    user --> app
    web -->|/admin/v1| app
    app --> mysql
    app --> kafka
    app --> ext
```

### 1.1 애플리케이션은 하나만 실행한다

스캐너와 워커가 겹쳐 돌지 않도록 복제 수는 1이다. 늘리지 않는다. Deployment가 아니라 StatefulSet을 쓴다. Deployment는 파드를 지우면 이전 파드가 끝나기 전에 새 파드를 띄우지만, StatefulSet은 이전 파드가 끝난 뒤에만 띄운다. 그래서 새 버전을 배포하는 동안에는 API가 잠시 멈춘다.

시드 명령도 애플리케이션을 한 번 더 띄우므로, 클러스터용 시드 스크립트는 스캐너, 워커, 컨슈머, 배치 스케줄, Outbox 릴레이를 끄고 실행한다.

### 1.2 비밀값

[개발지시서 3장](process/work-packages.md)에서 비밀로 정한 설정은 Secret `stablepg-secret`에, 나머지는 ConfigMap `stablepg-config`에 넣는다. 저장소에는 둘 다 없고 `configure.sh`가 `.env`에서 만든다. compose와 달리 DB 비밀번호의 기본값이 없으므로 `DB_PASSWORD`를 정해야 한다.

Secret은 암호화가 아니라 분리다. 네임스페이스의 Secret을 읽을 수 있는 사람은 값을 볼 수 있다.

### 1.3 네트워크

- 모든 연결을 막고 필요한 것만 연다. MySQL과 Kafka에는 애플리케이션만 붙는다.
- 애플리케이션은 클러스터 밖으로 공인 IPv4에만 연결한다. 웹훅 주소 검사와 실제 연결 사이에 DNS 응답이 내부 주소로 바뀌어도 여기서 막힌다. IPv6는 열지 않았다.
- 관리 포트(8081, 상태 확인과 지표)는 인증이 없으므로 Service와 네트워크 정책에서 열지 않았다. Prometheus와 Grafana는 이 구성에 들어 있지 않다. 지표를 모으려면 수집기 파드에서 오는 연결만 따로 연다.
- 네트워크 정책은 지원하는 CNI에서만 적용된다. kind의 기본 CNI는 지원한다. 다른 클러스터에서는 3장의 확인을 먼저 한다.
- Ingress는 두지 않았다. 화면과 API는 `kubectl port-forward`로 연다.

## 2. 종단 흐름 자동 확인

필요한 것: Docker, kind, kubectl, Python 3, OpenSSL, JDK 21

```bash
deploy/k8s/e2e.sh
```

스크립트는 `stablepg-e2e` 클러스터를 새로 만들고, 끝나면 지운다. 키와 비밀번호, kubeconfig는 저장소 밖 임시 폴더에 새로 만들고 함께 지운다. 사용자의 kubectl 설정은 바꾸지 않는다. `K8S_KEEP=1`을 주면 클러스터와 임시 폴더를 남긴다.

[테스트넷 절차서](e2e-testnet.md)와 같은 단계와 금액을 쓰고, 값이 다르면 실패로 끝난다. 단위는 토큰이다.

| 단계 | 확인하는 값 |
| --- | --- |
| 배포 | 모든 파드 준비, 스캐너 시작 |
| 네트워크 정책 | MySQL·Kafka·anvil은 연결됨, 다른 네임스페이스의 파드와 Kubernetes API는 막힘 |
| 1~3. 결제 100, 250, 40과 입금 | 승인 3건, 수집 3건, 수탁 지갑 390 |
| 4. 부분 환불 100 | 구매자 지갑 100, 결제 `PARTIAL_REFUNDED` |
| 5. 10 결제에 15 입금 | 과다 입금 불일치 5, 수탁 지갑 305 |
| 6. 정산과 지급 | 승인 400, 환불 100, 수수료 3, 지급 297이 정산 지갑에 도착 |
| 7. 대사 | 대상 17, 일치 16, 불일치는 과다 입금 1건뿐, 합계 비교(REC-06) 일치 |
| 8. 원장 | 차변 합 = 대변 합, 수탁 지갑 온체인 잔액 = `CUSTODY_VAULT` = 8, 입금 주소 = `CUSTODY_DEPOSIT` = 0 |

- 정산과 대사는 지난 날만 기준일로 받는다. 5단계 뒤에 애플리케이션을 0으로 줄이고 업무 테이블의 시각을 하루 앞당긴 다음 다시 1로 늘린다. [장애 재현](../deploy/chaos/README.md)과 같은 방법이다.
- 정산과 대사 실행 요청은 백오피스 화면(nginx)의 `/admin/v1`을 거쳐 보낸다.
- 대사 Job의 합계 비교(REC-06)는 최근 블록을 빼고 비교한다. 지급까지 비교 범위에 들어가도록 대사 전에 블록을 80개 더 만든다.
- 한국 시간 자정 가까이에 실행하면 거래가 이틀에 나뉘어 값이 달라질 수 있다.

## 3. 직접 배포

`.env`를 [README](../README.md)의 실행 방법 1번대로 채우고 `DB_PASSWORD`를 정한다. compose용으로 `DB_URL`이나 `KAFKA_BOOTSTRAP_SERVERS`를 적어 두었다면 비운다. 비어 있으면 클러스터 안의 MySQL과 Kafka를 쓴다.

1. 클러스터를 만들고 이미지를 넣는다. 두 번째 인자는 `.env`의 `TOKEN_DECIMALS`와 같은 값이다.

   ```bash
   kind create cluster --name stablepg --config deploy/k8s/kind.yaml
   ```

   ```bash
   deploy/k8s/load-images.sh stablepg 6
   ```

2. 설정을 넣고 배포한다. 현재 kubectl 컨텍스트에 적용되므로 먼저 `kubectl config current-context`로 확인한다.

   ```bash
   deploy/k8s/configure.sh
   ```

   ```bash
   kubectl apply -k deploy/k8s/base
   ```

   ```bash
   kubectl -n stablepg rollout status statefulset/app --timeout 420s
   ```

3. 가맹점과 백오피스 계정을 만든다. API 키와 서명 비밀키는 화면에 한 번만 나온다.

   ```bash
   deploy/k8s/seed-merchant.sh <정산 지갑 주소> "로컬 가맹점" 100
   ```

   ```bash
   deploy/k8s/seed-admin.sh <로그인 아이디> APPROVER
   ```

4. 화면과 API를 연다. 화면은 `http://localhost:8088`, 가맹점 API는 `http://localhost:8080`이다. 명령마다 터미널 하나를 쓴다.

   ```bash
   kubectl -n stablepg port-forward svc/admin-web 8088:8080
   ```

   ```bash
   kubectl -n stablepg port-forward svc/app 8080:8080
   ```

5. 상태 확인과 지표는 파드에 직접 연결해 본다.

   ```bash
   kubectl -n stablepg port-forward pod/app-0 8081:8081
   ```

네트워크 정책이 실제로 적용되는지는 애플리케이션 파드에서 Kubernetes API(내부 주소)에 붙어 확인한다. 적용됐으면 5초 뒤 실패하고, `연결됨`이 나오면 적용되지 않은 것이다.

```bash
kubectl -n stablepg exec app-0 -c app -- timeout 5 bash -c 'exec 3<>/dev/tcp/kubernetes.default.svc/443 && echo 연결됨'
```

## 4. 운영 중 바꿀 때

- 설정을 바꾸면 `configure.sh`를 다시 실행하고 애플리케이션을 다시 띄운다.

  ```bash
  kubectl -n stablepg rollout restart statefulset/app
  ```

- `DB_PASSWORD`는 MySQL 볼륨이 비어 있는 첫 기동에만 반영된다. 나중에 바꾸려면 MySQL에서 계정 비밀번호를 먼저 바꾼다.
- `TOKEN_DECIMALS`를 바꾸면 화면 이미지도 다시 만들어야 한다.
- 필수 설정이 빠지면 `app-0`이 기동에 실패하고 로그에 빠진 이름이 나온다. `.env`를 고치고 `configure.sh`를 다시 실행하면 다음 재시도 때 새 값으로 뜬다.
- 매니페스트를 잘못 바꿔(예: 없는 이미지 이름) `app-0`이 뜨지 못하면, 매니페스트를 고쳐 적용한 뒤 파드도 지워야 한다. StatefulSet은 준비되지 않은 파드를 스스로 바꾸지 않는다.

  ```bash
  kubectl -n stablepg delete pod app-0
  ```

- 클러스터를 지우면 MySQL과 Kafka의 데이터도 지워진다.

  ```bash
  kind delete cluster --name stablepg
  ```
