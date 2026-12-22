#!/usr/bin/env bash

#
# Copyright (c) 2026, The Latte Project
#
# Licensed under the MIT License. See LICENSE in the project root for full license text.
#
# Runs on the EC2 instance, started by bench.sh. Installs the JDK and Latte, unpacks the commit bench.sh sent as a git
# bundle, builds the library, runs run-benchmarks.sh, and leaves the results in ~/bench/export for bench.sh to fetch.
#
# Usage: remote-run.sh <commit> [run-benchmarks.sh options]
#
# Files in ~/bench that bench.sh reads:
#   pid         this script's process id, while it runs
#   exit-code   this script's exit code, written when it ends
#   export/     the results JSON
#

set -euo pipefail

if [[ $# -lt 1 ]]; then
  echo "Usage: $0 <commit> [run-benchmarks.sh options]" >&2
  exit 1
fi

COMMIT="$1"
shift

WORK="${HOME}/bench"
REPO="${WORK}/http"
EXPORT="${WORK}/export"

echo $$ >"${WORK}/pid"
trap 'echo $? >"${WORK}/exit-code"; rm -f "${WORK}/pid"' EXIT

step() {
  echo ""
  echo "=== [$(date -u +%H:%M:%S)] $* ==="
}

# --- Tools from first boot ---

step "Waiting for the first-boot package install"
# The exit code says how cloud-init as a whole went. What matters here is whether the tools are present.
cloud-init status --wait >/dev/null 2>&1 || true
for cmd in curl git jq lsof wrk h2load; do
  command -v "${cmd}" >/dev/null || {
    echo "ERROR: [${cmd}] is not installed. See /var/log/cloud-init-output.log." >&2
    exit 1
  }
done

# --- JDK and Latte ---
# The same steps as .github/workflows/test.yml.

step "Installing javaenv, Latte and JDK 25"
export PATH="${HOME}/.local/bin:${PATH}"
curl -fsSL https://lattejava.org/javaenv/install | bash
curl -fsSL https://lattejava.org/cli/install | bash
javaenv install 25

JAVA_HOME="$(JAVAENV_VERSION=25 javaenv home)"
export JAVA_HOME
export PATH="${JAVA_HOME}/bin:${PATH}"
java -version

# The CI workflow writes this placeholder file before it builds. Nothing is published from here.
mkdir -p "${HOME}/.config/latte"
if [[ ! -f "${HOME}/.config/latte/config.properties" ]]; then
  cat >"${HOME}/.config/latte/config.properties" <<'EOF'
latteRepositoryS3AccessKeyID=unused
latteRepositoryS3SecretAccessKey=unused
latteRepositoryS3URL=https://unused.r2.cloudflarestorage.com
EOF
fi

# --- Source ---

step "Unpacking commit [${COMMIT}]"
rm -rf "${REPO}" "${EXPORT}"
mkdir -p "${EXPORT}"
git init --quiet "${REPO}"
git -C "${REPO}" fetch --quiet "${WORK}/repo.bundle" HEAD
git -C "${REPO}" checkout --quiet --detach FETCH_HEAD

ACTUAL="$(git -C "${REPO}" rev-parse HEAD)"
if [[ "${ACTUAL}" != "${COMMIT}" ]]; then
  echo "ERROR: The bundle holds commit [${ACTUAL}], expected [${COMMIT}]." >&2
  exit 1
fi

# --- Build ---
# The benchmark servers depend on the integration build of the library, so it has to be published locally first.

step "Building the library"
cd "${REPO}"
latte clean int --skipTests

# --- Benchmarks ---

step "Running the benchmarks: run-benchmarks.sh $*"
cd "${REPO}/benchmarks"
./run-benchmarks.sh "$@"

# --- Export ---

step "Collecting the results"
FOUND=0
for file in results/*.json; do
  # latest.json is a copy of the run's own file.
  if [[ -e "${file}" && "$(basename "${file}")" != "latest.json" ]]; then
    cp "${file}" "${EXPORT}/"
    echo "  ${file}"
    FOUND=1
  fi
done

if [[ "${FOUND}" -eq 0 ]]; then
  echo "ERROR: run-benchmarks.sh wrote no results file." >&2
  exit 1
fi

step "Done"
