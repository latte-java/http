#!/usr/bin/env bash
# Fuzzes the parsers with Jazzer inside Docker. Nothing is installed on the host.
#
#   tools/fuzz.sh [--seconds=N] [--target=Name[,Name...]] [--jobs=N]
#
#   --seconds  how long to fuzz each target (default 60)
#   --target   the targets to run, by class name, e.g. HPACKDecoderFuzzer (default: every *Fuzzer class in fuzz/src)
#   --jobs     how many targets run at once, one CPU each (default 4)
#
# Exits non-zero when any target has a finding. The inputs are written to build/fuzz/crashes/<target>/ and the stack of
# each one is in build/fuzz/logs/<target>.log.
set -euo pipefail

SECONDS_PER_TARGET=60
TARGETS=""
JOBS=4
for arg in "$@"; do
  case "${arg}" in
    --seconds=*) SECONDS_PER_TARGET="${arg#*=}" ;;
    --target=*) TARGETS="${arg#*=}" ;;
    --jobs=*) JOBS="${arg#*=}" ;;
    *) echo "Unknown argument [${arg}]. Usage: tools/fuzz.sh [--seconds=N] [--target=Name[,Name...]] [--jobs=N]" >&2; exit 2 ;;
  esac
done

if ! [[ "${SECONDS_PER_TARGET}" =~ ^[1-9][0-9]*$ && "${JOBS}" =~ ^[1-9][0-9]*$ ]]; then
  echo "--seconds and --jobs must be positive integers" >&2
  exit 2
fi

if ! command -v docker > /dev/null 2>&1; then
  echo "The fuzz target needs Docker and the [docker] command was not found. Install Docker and try again." >&2
  exit 1
fi

if ! docker info > /dev/null 2>&1; then
  echo "The fuzz target needs Docker and the Docker daemon is not running or can't be reached. Start it and try again." >&2
  exit 1
fi

ARCHITECTURE="$(docker info --format '{{.Architecture}}')"
if [[ "${ARCHITECTURE}" != "aarch64" && "${ARCHITECTURE}" != "arm64" ]]; then
  echo "The fuzz target is pinned to the linux/arm64 build of Jazzer and Docker runs [${ARCHITECTURE}]." >&2
  echo "To support it, add that architecture's Jazzer tarball and sha256 to tools/fuzz/Dockerfile." >&2
  exit 1
fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
IMAGE="latte-http-fuzz"
mkdir -p "${ROOT}/build/fuzz"

docker build --quiet --tag "${IMAGE}" "${ROOT}/tools/fuzz" > /dev/null

exec docker run --rm \
    --cpus "${JOBS}" \
    --memory "$((JOBS * 3))g" \
    --network none \
    --user "$(id -u):$(id -g)" \
    --volume "${ROOT}:/repo:ro" \
    --volume "${ROOT}/build/fuzz:/out" \
    "${IMAGE}" "${SECONDS_PER_TARGET}" "${JOBS}" "${TARGETS}"
