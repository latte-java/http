#!/usr/bin/env bash
# Download h2spec for the host platform into build/h2spec, verifying the archive's SHA-256.
set -euo pipefail

VERSION="2.6.0"
DIR="build"
BIN="${DIR}/h2spec"

if [[ -x "${BIN}" ]]; then
  echo "h2spec already present at ${BIN}"
  exit 0
fi

mkdir -p "${DIR}"

case "$(uname -s)-$(uname -m)" in
  Darwin-arm64|Darwin-x86_64)
    ASSET="h2spec_darwin_amd64.tar.gz"
    SHA256="981cb9f90a6f5e36300063022bd4eb7438d3dcf66d63a146a8541359697d1601"
    ;;
  Linux-x86_64)
    ASSET="h2spec_linux_amd64.tar.gz"
    SHA256="157ee0de702e01ad40e752dbf074b366027e550c8e7504f9450da2809e279318"
    ;;
  *) echo "unsupported platform $(uname -s)-$(uname -m)" >&2; exit 1 ;;
esac

URL="https://github.com/summerwind/h2spec/releases/download/v${VERSION}/${ASSET}"
echo "Downloading ${URL}"
curl -fsSL "${URL}" -o "${DIR}/h2spec.tar.gz"

# The release publishes no checksum file, so the expected hashes above were taken from the release archives themselves.
if command -v sha256sum > /dev/null; then
  ACTUAL="$(sha256sum "${DIR}/h2spec.tar.gz" | cut -d ' ' -f 1)"
else
  ACTUAL="$(shasum -a 256 "${DIR}/h2spec.tar.gz" | cut -d ' ' -f 1)"
fi
if [[ "${ACTUAL}" != "${SHA256}" ]]; then
  rm "${DIR}/h2spec.tar.gz"
  echo "checksum mismatch for ${ASSET}: expected ${SHA256}, got ${ACTUAL}" >&2
  exit 1
fi

tar -xzf "${DIR}/h2spec.tar.gz" -C "${DIR}"
rm "${DIR}/h2spec.tar.gz"
chmod +x "${BIN}"
echo "Installed h2spec ${VERSION} at ${BIN}"
