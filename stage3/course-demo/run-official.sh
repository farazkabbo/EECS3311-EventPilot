#!/usr/bin/env bash
# Runs the official KUMA evaluation of EventPilot N times (default 10), one Case per run.
#   ./run-official.sh            # 10 Cases, up to 5 Inputs each
#   RUNS=1 ./run-official.sh     # one Case (retest)
# Keys are read silently, kept only in this shell's environment and unset at the end.
# Each official run uses KUMA credit (Case generation + Judge) and model credit.
set -euo pipefail
cd "$(dirname "$0")"
RUNS="${RUNS:-10}"
START="${START:-1}"  # first case number (e.g. START=2 RUNS=9 continues after case 01)
export KUMA_MAX_STEPS="${KUMA_MAX_STEPS:-5}"
export LLM_PROVIDER="${LLM_PROVIDER:-claude}" LLM_MODEL="${LLM_MODEL:-claude-sonnet-5-5}" LLM_LIGHT_MODEL="${LLM_LIGHT_MODEL:-claude-haiku-5-5}"
[ -n "${KUMA_API_KEY:-}" ] || { read -rsp 'KUMA API key: ' KUMA_API_KEY; echo; }
if [ "$LLM_PROVIDER" = claude ] && [ -z "${ANTHROPIC_API_KEY:-}" ]; then read -rsp 'Anthropic API key: ' ANTHROPIC_API_KEY; echo; fi
export KUMA_API_KEY ANTHROPIC_API_KEY
trap 'unset KUMA_API_KEY ANTHROPIC_API_KEY' EXIT

mkdir -p results evidence/official
RESULTS="$(pwd -W 2>/dev/null || pwd)/results"
for i in $(seq "$START" "$((START + RUNS - 1))"); do
  log="evidence/official/run-$(printf %02d "$i")-$(date +%Y%m%d-%H%M%S).log"
  echo "=== Official KUMA Case $i -> $log"
  MSYS_NO_PATHCONV=1 docker run --rm -e KUMA_API_KEY -e ANTHROPIC_API_KEY -e LLM_PROVIDER -e LLM_MODEL \
    -e LLM_LIGHT_MODEL -e KUMA_MAX_STEPS --mount "type=bind,source=$RESULTS,target=/results" \
    java-agent-eval:course 2>&1 | sed -E 's/sk-[A-Za-z0-9_-]{8,}/sk-[REDACTED]/g' | tee "$log" \
    || echo "WARNING: run $i failed; results kept - check $log before retrying" >&2
done
python summarize_results.py
