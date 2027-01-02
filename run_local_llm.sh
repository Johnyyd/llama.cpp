#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="${PROJECT_ROOT:-$SCRIPT_DIR}"
MODEL_PATH="${MODEL_PATH:-$PROJECT_ROOT/models/WhiteRabbitNeo-2.5-Qwen-2.5-Coder-7B.Q4_K_M.gguf}"
MODEL_PATH="${MODEL_PATH/#\~/$HOME}"
MODEL_NAME="${MODEL_PATH##*/}"

# Use a small context and batches to fit the local GPU.
QNT_CTX="${QNT_CTX:-8196}"
NGL="${NGL:-all}"
BATCH_SIZE="${BATCH_SIZE:-128}"
UBATCH_SIZE="${UBATCH_SIZE:-64}"
DEVICE="${DEVICE:-Vulkan0}"
THREADS="${THREADS:-4}"
HOST="${HOST:-127.0.0.1}"
PORT="${PORT:-8090}"
if [[ -z "${LLAMA_SERVER_BIN:-}" ]]; then
  if [[ -x "$PROJECT_ROOT/build-master-vulkan/bin/llama-server" ]]; then
    LLAMA_SERVER_BIN="$PROJECT_ROOT/build-master-vulkan/bin/llama-server"
  else
    LLAMA_SERVER_BIN="llama-server"
  fi
fi
RPC_WORKERS="${RPC_WORKERS-192.168.100.100:8090,192.168.100.197:8090,192.168.100.152:50052}"
TENSOR_SPLIT="${TENSOR_SPLIT:-1,1,1,100}"
VRAM_RESERVE_MIB="${VRAM_RESERVE_MIB:-410}"
WORKER_STATUS_TARGETS="${WORKER_STATUS_TARGETS-http://192.168.100.100:8091/worker/event,http://192.168.100.197:8091/worker/event}"
LLAMA_LOG_FILE="${LLAMA_LOG_FILE:-/tmp/llama_output.$$.log}"

if [[ ! -f "$MODEL_PATH" ]]; then
  echo "model not found: $MODEL_PATH" >&2
  echo "fetch it with: python3 scripts/fetch_qwen3_coder.py" >&2
  echo "or set MODEL_PATH=/path/to/model.gguf" >&2
  exit 1
fi

if [[ "$LLAMA_SERVER_BIN" != */* ]]; then
  SERVER_BIN_NAME="$LLAMA_SERVER_BIN"
  if ! LLAMA_SERVER_BIN="$(command -v "$SERVER_BIN_NAME")"; then
    echo "llama-server not found in PATH: $SERVER_BIN_NAME" >&2
    exit 1
  fi
fi

if [[ ! -x "$LLAMA_SERVER_BIN" ]]; then
  echo "llama-server not found or not executable: $LLAMA_SERVER_BIN" >&2
  exit 1
fi

SERVER_BIN_DIR="$(cd -- "$(dirname -- "$LLAMA_SERVER_BIN")" && pwd)"
# Use backend libraries built with the selected llama-server binary.
export LD_LIBRARY_PATH="$SERVER_BIN_DIR${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"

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

notify_workers() {
  local event_type="$1"
  local message="${2:-}"
  local payload target
  local -a targets

  IFS=',' read -r -a targets <<< "$WORKER_STATUS_TARGETS"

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
  -b "$BATCH_SIZE"
  -ub "$UBATCH_SIZE"
  -np 1
  -fa on
  -ctk q8_0
  -ctv q8_0
  --fit on
  --fit-target "$VRAM_RESERVE_MIB"
  --jinja
  --host "$HOST"
  --port "$PORT"
)
if [[ -n "$RPC_WORKERS" ]]; then
  server_args+=(--rpc "$RPC_WORKERS")
  if [[ -n "$TENSOR_SPLIT" ]]; then
    server_args+=(--tensor-split "$TENSOR_SPLIT")
  fi
  if [[ "$DEVICE" =~ ^Vulkan([0-9]+)$ && -z "${GGML_VK_VISIBLE_DEVICES:-}" ]]; then
    export GGML_VK_VISIBLE_DEVICES="${BASH_REMATCH[1]}"
  fi
  echo "RPC workers: $RPC_WORKERS"
  if [[ -n "${GGML_VK_VISIBLE_DEVICES:-}" ]]; then
    echo "Local GPU: Vulkan device $GGML_VK_VISIBLE_DEVICES + RPC devices auto-selected"
  else
    echo "RPC enabled: local GPU(s) and RPC devices are auto-selected"
  fi
else
  if [[ -n "$DEVICE" ]]; then
    server_args+=(--device "$DEVICE")
  fi
  echo "warning: RPC_WORKERS is not set; Android devices will only receive status events, not RPC work" >&2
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
    usage_summary="$(python3 -c '
import json, re, sys

def fmt(value):
    return f"{value:.1f}".rstrip("0").rstrip(".")

breakdown = None
buffers = {}
with open(sys.argv[1], "r", errors="replace") as f:
    for line in f:
        try:
            obj = json.loads(line)
        except Exception:
            continue
        if obj.get("type") == "fit_memory_breakdown":
            breakdown = obj.get("data", {})
            continue
        msg = obj.get("msg", "")
        m = re.search(r"load_tensors:\s+(\S+)\s+model buffer size\s*=\s*([0-9.]+)\s*(\w+)", msg)
        if m:
            key = f"{m.group(1)} ({m.group(3)})"
            buffers[key] = buffers.get(key, 0.0) + float(m.group(2))

parts = []
if breakdown:
    unit = breakdown.get("unit", "MiB")
    for row in breakdown.get("rows", []):
        kind = row.get("kind")
        if kind == "device":
            name = row.get("description") or row.get("name") or "device"
        elif kind == "host":
            name = "Host"
        else:
            continue
        used = row.get("model", 0) + row.get("context", 0) + row.get("compute", 0)
        parts.append(f"{name}: {fmt(used)} {unit}")
if not parts:
    parts = [f"{k}: {fmt(v)}" for k, v in buffers.items()]
print(", ".join(parts))
' "$LLAMA_LOG_FILE" 2>/dev/null || true)"
    if [[ -n "$usage_summary" ]]; then
      echo "Device allocation: $usage_summary"
    fi
    notify_workers model_loaded "$usage_summary"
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
