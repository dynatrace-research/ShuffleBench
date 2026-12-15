#!/usr/bin/env bash
# Run the Theodolite executions of one worker count, one at a time.
#
# All executions share the same Kafka input/output topics and the `sut`
# node group, so they MUST run one at a time. This script applies each
# execution, waits for Theodolite to mark it Succeeded/Failure/Stopped, then
# deletes the CR (so the operator accepts a fresh run) and moves on. Theodolite
# deploys and removes the system under test per execution.
#
# Usage (from this directory, after ./generate.py):
#   ./run-executions.sh stateful/7w                          # every execution under stateful/7w/
#   ./run-executions.sh stateful/7w spark-rtm-tws-sel1000-ss08192   # one, by folder name
#   ./run-executions.sh stateful/7w 'spark-*'                # a glob
#   ./run-executions.sh stateless/10w 'flink-*' 'kstreams-*' # several globs
#   ./run-executions.sh --list stateful/7w                   # print the matrix and exit
#
# Env:
#   NS            Kubernetes namespace (default: default)
#   WAIT_TIMEOUT  per-execution timeout, e.g. 90m (default: 90m)
#   COOLDOWN      seconds between executions (default: 30)
#
# Prerequisite: the Theodolite benchmarks (shuffle-flink, shuffle-kstreams,
# shuffle-spark) and their ConfigMaps are installed
# (kubernetes/scripts/install-theodolite.sh).

set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NS="${NS:-default}"
WAIT_TIMEOUT="${WAIT_TIMEOUT:-90m}"
COOLDOWN="${COOLDOWN:-30}"

usage() {
  sed -n '2,30p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}

if [[ "${1:-}" == "--help" || "${1:-}" == "-h" ]]; then
  usage
  exit 0
fi

LIST_ONLY=""
if [[ "${1:-}" == "--list" ]]; then
  LIST_ONLY="1"
  shift
fi

CLUSTER="${1:-}"
if [[ -z "${CLUSTER}" ]]; then
  echo "ERROR: first argument must be a study/worker-count folder (e.g. stateful/7w)." >&2
  usage >&2
  exit 2
fi
shift || true

CLUSTER_DIR="${HERE}/${CLUSTER}"
if [[ ! -d "${CLUSTER_DIR}" ]]; then
  echo "ERROR: no such cluster dir: ${CLUSTER_DIR}" >&2
  exit 2
fi

# Build the list of run directories (sorted). Optional positional args are
# run-name globs to filter (e.g. 'spark-*', 'flink-stateful-sel5000-ss00032').
declare -a RUN_DIRS=()
if [[ $# -eq 0 ]]; then
  while IFS= read -r d; do RUN_DIRS+=("$d"); done \
    < <(find "${CLUSTER_DIR}" -mindepth 1 -maxdepth 1 -type d | sort)
else
  for pattern in "$@"; do
    matched=""
    while IFS= read -r d; do
      RUN_DIRS+=("$d"); matched="1"
    done < <(find "${CLUSTER_DIR}" -mindepth 1 -maxdepth 1 -type d -name "${pattern}" | sort)
    if [[ -z "${matched}" ]]; then
      echo "WARN: no run dirs matched '${pattern}' under ${CLUSTER_DIR}" >&2
    fi
  done
fi

if [[ ${#RUN_DIRS[@]} -eq 0 ]]; then
  echo "ERROR: nothing to run under ${CLUSTER_DIR}" >&2
  exit 3
fi

list_matrix() {
  printf "%-40s  %s\n" "RUN" "EXECUTION NAME"
  for d in "${RUN_DIRS[@]}"; do
    local y="${d}/execution.yaml"
    [[ -f "${y}" ]] || continue
    local n
    n=$(awk '/^  name:/ {print $2; exit}' "${y}")
    printf "%-40s  %s\n" "$(basename "${d}")" "${n}"
  done
}

if [[ -n "${LIST_ONLY}" ]]; then
  list_matrix
  exit 0
fi

parse_timeout_seconds() {
  local v="$1"
  case "${v}" in
    *h) echo $(( ${v%h} * 3600 ));;
    *m) echo $(( ${v%m} * 60 ));;
    *s) echo "${v%s}";;
    *)  echo "${v}";;
  esac
}

wait_for_execution() {
  local exec_name="$1"
  echo "[run-executions] waiting up to ${WAIT_TIMEOUT} for execution/${exec_name} ..."
  local deadline_s=$(( $(date +%s) + $(parse_timeout_seconds "${WAIT_TIMEOUT}") ))
  while true; do
    local state
    state=$(kubectl -n "${NS}" get execution "${exec_name}" \
              -o jsonpath='{.status.executionState}' 2>/dev/null || echo "")
    case "${state}" in
      Succeeded|Failure|Stopped)
        echo "[run-executions] execution/${exec_name} finished: ${state}"
        return 0
        ;;
    esac
    if [[ $(date +%s) -ge ${deadline_s} ]]; then
      echo "[run-executions] TIMEOUT waiting for execution/${exec_name} (state=${state:-Pending})" >&2
      return 1
    fi
    sleep 10
  done
}

echo "[run-executions] cluster=${CLUSTER}  runs=${#RUN_DIRS[@]}  ns=${NS}"
list_matrix

for d in "${RUN_DIRS[@]}"; do
  yaml="${d}/execution.yaml"
  if [[ ! -f "${yaml}" ]]; then
    echo "WARN: missing ${yaml}; skipping" >&2
    continue
  fi
  exec_name=$(awk '/^  name:/ {print $2; exit}' "${yaml}")
  if [[ -z "${exec_name}" ]]; then
    echo "ERROR: could not parse metadata.name from ${yaml}" >&2
    exit 4
  fi

  echo
  echo "============================================================"
  echo "[run-executions] $(basename "${d}")"
  echo "[run-executions] execution: ${exec_name}"
  echo "============================================================"

  # Delete any prior CR of the same name so Theodolite accepts a fresh run.
  kubectl -n "${NS}" delete execution "${exec_name}" --ignore-not-found=true --wait=true
  kubectl -n "${NS}" apply -f "${yaml}"

  if ! wait_for_execution "${exec_name}"; then
    echo "[run-executions] aborting after ${exec_name} timeout" >&2
    exit 5
  fi

  echo "[run-executions] cooldown ${COOLDOWN}s before next run ..."
  sleep "${COOLDOWN}"
done

echo
echo "[run-executions] all ${#RUN_DIRS[@]} run(s) completed for cluster ${CLUSTER}."

