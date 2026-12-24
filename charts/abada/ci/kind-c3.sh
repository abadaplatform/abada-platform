#!/usr/bin/env bash
# The Kubernetes gate (M7 C3) on kind, after kind-smoke.sh and kind-c2.sh:
#   1. the release end-to-end test through the cluster's ingress;
#   2. 50 agent tasks in flight, an engine pod then a worker pod deleted;
#   3. a chart upgrade that replaces every pod, with work in flight.
# Evidence goes to ABADA_GATE_REPORT_DIR (default ./kubernetes-gate-report).
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
gate="$root/charts/abada/ci/gate"
export ABADA_NAMESPACE="${ABADA_NAMESPACE:-abada}"
export ABADA_RELEASE="${ABADA_RELEASE:-abada}"
export ABADA_BASE_URL="${ABADA_BASE_URL:-http://abada.localhost}"
export ABADA_GATE_REPORT_DIR="${ABADA_GATE_REPORT_DIR:-$PWD/kubernetes-gate-report}"
mkdir -p "$ABADA_GATE_REPORT_DIR"

echo "## 1. Release end-to-end test"
ABADA_SMOKE_TARGET=kubernetes ABADA_SMOKE_API_URL="$ABADA_BASE_URL/api" ABADA_SMOKE_OIDC_URL="$ABADA_BASE_URL/auth" \
  "$root/scripts/test/smoke-dev-platform.sh" | tee "$ABADA_GATE_REPORT_DIR/end-to-end.log"

echo "## Three engine replicas, three workers and the scripted model"
kubectl -n "$ABADA_NAMESPACE" create configmap mock-llm --from-file="$root/scripts/test/m1-exit-demo/mock_llm.py" \
  --dry-run=client -o yaml | kubectl -n "$ABADA_NAMESPACE" apply -f -
kubectl -n "$ABADA_NAMESPACE" apply -f "$gate/mock-llm.yaml"
helm upgrade "$ABADA_RELEASE" "$root/charts/abada" -n "$ABADA_NAMESPACE" --reuse-values \
  -f "$gate/values-gate.yaml" --wait --timeout 15m
kubectl -n "$ABADA_NAMESPACE" rollout status deployment/mock-llm --timeout=300s

# What was tested: the commit, the chart and the image digests that ran.
kubectl -n "$ABADA_NAMESPACE" get pods -l app.kubernetes.io/instance="$ABADA_RELEASE" -o json \
  | jq --arg commit "$(git -C "$root" rev-parse HEAD)" \
       --arg chart "$(awk '/^version:/ {print $2}' "$root/charts/abada/Chart.yaml")" \
       '{commit: $commit, chart: $chart, images: ([.items[].status.containerStatuses[]? | {image, imageID}] | unique)}' \
  | tee "$ABADA_GATE_REPORT_DIR/candidate.json"

python3 "$gate/scenarios.py"
