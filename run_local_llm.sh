#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="${PROJECT_ROOT:-$SCRIPT_DIR}"
# LD_LIBRARY_PATH prioritizes RPC build (contains libggml-rpc.so.1)
export LD_LIBRARY_PATH="$SCRIPT_DIR/build-rpc/bin${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
MODEL_PATH="${MODEL_PATH:-$PROJECT_ROOT/models/WhiteRabbitNeo-2.5-Qwen-2.5-Coder-7B.Q4_K_M.gguf}"
MODEL_PATH="${MODEL_PATH/#\~/$HOME}"
MODEL_NAME="${MODEL_PATH##*/}"

# Match llama-server `-c` with qnt-cli `QNT_CTX`.
QNT_CTX="${QNT_CTX:-16384}"
NGL="${NGL:-18}"
THREADS="${THREADS:-4}"
HOST="${HOST:-127.0.0.1}"
PORT="${PORT:-8090}"
LLAMA_SERVER_BIN="${LLAMA_SERVER_BIN:-$SCRIPT_DIR/build-rpc/bin/llama-server}"
# Comma-separated HOST[:PORT] RPC workers (Android worker app listens on 8090).
RPC_WORKERS="${RPC_WORKERS:-192.168.100.100:8090,192.168.100.197:8090,192.168.100.152:8090}"
LLAMA_LOG_FILE="${LLAMA_LOG_FILE:-/tmp/llama_output.$$.log}"

if [[ ! -f "$MODEL_PATH" ]]; then
  echo "model not found: $MODEL_PATH" >&2
  echo "fetch it with: python3 scripts/fetch_qwen3_coder.py" >&2
  echo "or set MODEL_PATH=/path/to/model.gguf" >&2
  exit 1
fi

if [[ ! -x "$LLAMA_SERVER_BIN" ]]; then
  echo "llama-server not found or not executable: $LLAMA_SERVER_BIN" >&2
  exit 1
fi

if ! command -v curl >/dev/null 2>&1; then
  echo "curl is required to check llama-server readiness" >&2
  exit 1
fi

if ! [[ "$QNT_CTX" =~ ^[0-9]+$ ]] || (( QNT_CTX < 32 )); then
  echo "QNT_CTX must be an integer >= 32" >&2
  exit 1
fi

if [[ -z "${LLAMA_API_KEY:-}" && -n "${AGENT_OPENAI_API_KEY:-}" ]]; then
  export LLAMA_API_KEY="$AGENT_OPENAI_API_KEY"
fi

worker_status_urls() {
  local endpoint host port
  local -a workers
  IFS=',' read -r -a workers <<< "$RPC_WORKERS"
  for endpoint in "${workers[@]}"; do
    endpoint="${endpoint//[[:space:]]/}"
    [[ -n "$endpoint" ]] || continue
    if [[ "$endpoint" == *:* ]]; then
      host="${endpoint%:*}"
      port="${endpoint##*:}"
    else
      host="$endpoint"
      port=8090
    fi
    [[ "$port" == "8090" ]] || continue
    printf 'http://%s:8091/worker/event\n' "$host"
  done
}

notify_workers() {
  local event_type="$1"
  local message="${2:-}"
  local payload target
  local -a targets

  if [[ "${WORKER_STATUS_TARGETS+x}" ]]; then
    IFS=',' read -r -a targets <<< "$WORKER_STATUS_TARGETS"
  else
    mapfile -t targets < <(worker_status_urls)
  fi

  [[ ${#targets[@]} -gt 0 ]] || return 0
  if ! command -v curl >/dev/null 2>&1 || ! command -v python3 >/dev/null 2>&1; then
    echo "warning: curl and python3 are required to notify Android Workers" >&2
    return 0
  fi

  payload="$(python3 -c 'import json,sys; print(json.dumps({"type":sys.argv[1],"model":sys.argv[2],"message":sys.argv[3]}))' \
    "$event_type" "$MODEL_NAME" "$message")"
  for target in "${targets[@]}"; do
    [[ -n "$target" ]] || continue
    if ! curl --silent --show-error --fail --connect-timeout 2 --max-time 4 \
      -H 'Content-Type: application/json' --data-binary "$payload" "$target" >/dev/null; then
      echo "warning: failed to send $event_type status to $target" >&2
    fi
  done
}

server_args=(
  -m "$MODEL_PATH"
  -ngl "$NGL"
  -t "$THREADS"
  -c "$QNT_CTX"
  -np 1
  -fa on
  -ctk q8_0
  -ctv q8_0
  --jinja
  --host "$HOST"
  --port "$PORT"
)
if [[ -n "$RPC_WORKERS" ]]; then
  server_args+=(--rpc "$RPC_WORKERS")
fi

: > "$LLAMA_LOG_FILE"

notify_workers model_loading
"$LLAMA_SERVER_BIN" "${server_args[@]}" \
  --log-file "$LLAMA_LOG_FILE" \
  --log-jsonl &
SERVER_PID=$!

cleanup() {
  if [[ -n "${SERVER_PID:-}" ]] && kill -0 "$SERVER_PID" 2>/dev/null; then
    kill "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
  fi
  if [[ -n "${TAIL_PID:-}" ]]; then
    kill "$TAIL_PID" 2>/dev/null || true
    wait "$TAIL_PID" 2>/dev/null || true
  fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

tail -n +1 -f "$LLAMA_LOG_FILE" &
TAIL_PID=$!

MODEL_READY=0
while kill -0 "$SERVER_PID" 2>/dev/null; do
  if grep -Fq 'model loaded' "$LLAMA_LOG_FILE" &&
    curl --silent --fail --max-time 2 "http://127.0.0.1:$PORT/health" >/dev/null 2>&1; then
    MODEL_READY=1
    notify_workers model_loaded
    break
  fi
  sleep 1
done

if (( MODEL_READY == 0 )); then
  if wait "$SERVER_PID"; then
    SERVER_EXIT_CODE=0
  else
    SERVER_EXIT_CODE=$?
  fi
  SERVER_PID=""
  if (( SERVER_EXIT_CODE == 0 )); then
    SERVER_EXIT_CODE=1
  fi
  notify_workers model_error "llama-server exited before the model was ready (exit code $SERVER_EXIT_CODE)"
  echo "llama-server exited before the model was ready (exit code $SERVER_EXIT_CODE)" >&2
  exit "$SERVER_EXIT_CODE"
fi

if wait "$SERVER_PID"; then
  SERVER_EXIT_CODE=0
else
  SERVER_EXIT_CODE=$?
fi
SERVER_PID=""
exit "$SERVER_EXIT_CODE"
