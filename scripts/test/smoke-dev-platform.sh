#!/usr/bin/env bash
# The release end-to-end test: authenticated deploy, start, engine restart with
# an open task, claim and completion. It runs against the Compose development
# stack by default, and against a Helm release on Kubernetes (M7 C3) with
# ABADA_SMOKE_TARGET=kubernetes, ABADA_NAMESPACE, ABADA_RELEASE and the two URLs.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
API_URL="${ABADA_SMOKE_API_URL:-http://api.localhost/api}"
OIDC_URL="${ABADA_SMOKE_OIDC_URL:-http://keycloak.localhost}"
TARGET="${ABADA_SMOKE_TARGET:-compose}"
NAMESPACE="${ABADA_NAMESPACE:-abada}"
ENGINE_DEPLOYMENT="deployment/${ABADA_RELEASE:-abada}-engine"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT
# Assertions are silent jq filters: name the one that failed.
set -E
trap 'echo "Error: smoke test failed at line $LINENO: $BASH_COMMAND" >&2' ERR

require_command() {
  command -v "$1" >/dev/null 2>&1 || { echo "Error: required command '$1' is unavailable" >&2; exit 69; }
}

require_command curl
require_command jq
case "$TARGET" in
  compose) require_command docker ;;
  kubernetes) require_command kubectl ;;
  *) echo "Error: ABADA_SMOKE_TARGET must be compose or kubernetes" >&2; exit 64 ;;
esac

COMPOSE=(docker compose --env-file "$ROOT_DIR/release/.env.dev.example" -f "$ROOT_DIR/compose.yaml" -f "$ROOT_DIR/compose.dev.yaml")

restart_engine() {
  if [[ "$TARGET" == kubernetes ]]; then
    kubectl -n "$NAMESPACE" rollout restart "$ENGINE_DEPLOYMENT"
    kubectl -n "$NAMESPACE" rollout status "$ENGINE_DEPLOYMENT" --timeout=600s
  else
    "${COMPOSE[@]}" restart abada-engine
  fi
}

engine_logs() {
  if [[ "$TARGET" == kubernetes ]]; then
    kubectl -n "$NAMESPACE" logs -l app.kubernetes.io/component=engine --tail=-1
  else
    "${COMPOSE[@]}" logs --no-color abada-engine
  fi
}

wait_for_health() {
  local attempts=0
  until curl --fail --silent --show-error "$API_URL/actuator/health/readiness" >"$TMP_DIR/health.json"; do
    attempts=$((attempts + 1))
    if [[ "$attempts" -ge 60 ]]; then
      echo "Error: engine did not become healthy within 120 seconds" >&2
      return 1
    fi
    sleep 2
  done
  jq -e '.status == "UP"' "$TMP_DIR/health.json" >/dev/null
}

if [[ "$TARGET" == kubernetes ]]; then
  kubectl -n "$NAMESPACE" get deployments,statefulsets,daemonsets -o name | sed 's|.*/||' >"$TMP_DIR/services"
else
  "${COMPOSE[@]}" config --services >"$TMP_DIR/services"
fi
if grep -Eq '^(otel-collector|grafana|prometheus|jaeger-volume-init|jaeger|loki|alloy|telemetry-health)$' "$TMP_DIR/services"; then
  echo "Error: telemetry services are present in the telemetry-disabled profile" >&2
  exit 1
fi

wait_for_health

curl --fail --silent --show-error \
  -X POST "$OIDC_URL/realms/abada-dev/protocol/openid-connect/token" \
  -H 'Content-Type: application/x-www-form-urlencoded' \
  --data-urlencode 'client_id=abada-frontend' \
  --data-urlencode 'username=alice' \
  --data-urlencode 'password=alice' \
  --data-urlencode 'grant_type=password' >"$TMP_DIR/token.json"
jq -e '.access_token | type == "string" and length > 0' "$TMP_DIR/token.json" >/dev/null
printf 'Authorization: Bearer %s\n' "$(jq -r '.access_token' "$TMP_DIR/token.json")" >"$TMP_DIR/auth.header"
chmod 600 "$TMP_DIR/auth.header"

curl --fail --silent --show-error \
  -H @"$TMP_DIR/auth.header" \
  -H "Idempotency-Key: platform-smoke-deploy-$(date +%s)" \
  -F "file=@$ROOT_DIR/release/samples/approval.bpmn;type=application/xml" \
  "$API_URL/v1/processes/deploy" >"$TMP_DIR/deployment.json"
jq -e '.processDefinitionId == "approval-quickstart" and (.version | type == "number")' "$TMP_DIR/deployment.json" >/dev/null

START_KEY="platform-smoke-start-$(date +%s)"
curl --fail --silent --show-error \
  -X POST \
  -H @"$TMP_DIR/auth.header" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $START_KEY" \
  --data '{"requestId":"platform-smoke"}' \
  "$API_URL/v1/processes/start?processId=approval-quickstart&username=alice" >"$TMP_DIR/start.json"
INSTANCE_ID="$(jq -er '.processInstanceId' "$TMP_DIR/start.json")"

curl --fail --silent --show-error \
  -H @"$TMP_DIR/auth.header" \
  "$API_URL/v1/tasks?status=AVAILABLE&size=100" >"$TMP_DIR/tasks-before-restart.json"
TASK_ID="$(jq -er --arg instance "$INSTANCE_ID" '[.[] | select(.processInstanceId == $instance)][0].id' "$TMP_DIR/tasks-before-restart.json")"

restart_engine >/dev/null
wait_for_health

curl --fail --silent --show-error \
  -H @"$TMP_DIR/auth.header" \
  "$API_URL/v1/tasks/$TASK_ID" >"$TMP_DIR/task-after-restart.json"
jq -e --arg instance "$INSTANCE_ID" '.processInstanceId == $instance and .status == "AVAILABLE"' "$TMP_DIR/task-after-restart.json" >/dev/null

curl --fail --silent --show-error \
  -X POST \
  -H @"$TMP_DIR/auth.header" \
  -H "Idempotency-Key: platform-smoke-claim-$TASK_ID" \
  "$API_URL/v1/tasks/claim?taskId=$TASK_ID" >"$TMP_DIR/claim.json"
jq -e '.status == "Claimed"' "$TMP_DIR/claim.json" >/dev/null

curl --fail --silent --show-error \
  -X POST \
  -H @"$TMP_DIR/auth.header" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: platform-smoke-complete-$TASK_ID" \
  --data '{"approved":true}' \
  "$API_URL/v1/tasks/complete?taskId=$TASK_ID" >"$TMP_DIR/complete.json"
jq -e '.status == "Completed"' "$TMP_DIR/complete.json" >/dev/null

curl --fail --silent --show-error \
  -H @"$TMP_DIR/auth.header" \
  "$API_URL/v1/processes/instances/$INSTANCE_ID" >"$TMP_DIR/instance.json"
jq -e '.status == "COMPLETED" and .variables.approved == true' "$TMP_DIR/instance.json" >/dev/null

engine_logs >"$TMP_DIR/engine.log"
if grep -Eqi 'failed to export|otel-collector|localhost:4318|connection.*4318' "$TMP_DIR/engine.log"; then
  echo "Error: telemetry-disabled engine attempted telemetry export" >&2
  exit 1
fi

echo "Platform smoke test passed ($TARGET): Studio workflow lifecycle - authenticated deploy, start, restart recovery, claim, and completion"
