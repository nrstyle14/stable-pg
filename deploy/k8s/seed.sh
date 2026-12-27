# seed-merchant.sh와 seed-admin.sh가 함께 쓰는 함수. 실행 중인 애플리케이션 파드 안에서 시드 명령을 한 번 실행한다.
# 결과(API 키 포함)는 이 화면에만 나오고 파드 로그에는 남지 않는다.
# 시드도 애플리케이션 전체를 띄우므로, 스캐너·워커·컨슈머가 실행 중인 애플리케이션과 겹쳐 돌지 않게 모두 끈다.
# 표준 입력이 있으면 백오피스 비밀번호로 넘긴다.
run_seed() {
  kubectl -n stablepg exec -i app-0 -c app -- bash -c '
    SEED_ADMIN_PASSWORD=$(cat); export SEED_ADMIN_PASSWORD
    unset JAVA_TOOL_OPTIONS
    exec java -Xmx256m -Duser.timezone=UTC -jar /app/app.jar "$@"' seed \
    --spring.main.web-application-type=none \
    --logging.level.root=WARN \
    --stablepg.scanner.enabled=false \
    --stablepg.sweep-worker.enabled=false \
    --stablepg.withdrawal-worker.enabled=false \
    --stablepg.webhook-worker.enabled=false \
    --stablepg.outbox.relay-enabled=false \
    --stablepg.batch.scheduler-enabled=false \
    --stablepg.metrics.refresh-enabled=false \
    --stablepg.consumers.auto-startup=false \
    "$@"
}
