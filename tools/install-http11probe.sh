#!/usr/bin/env bash
# Build the Http11Probe Docker image from tools/http11probe.Dockerfile and record its tag in build/http11probe-image.txt.
# The tag is a hash of the Dockerfile, so the image is rebuilt only when a pin in it changes.
set -euo pipefail

DOCKERFILE="$(dirname "$0")/http11probe.Dockerfile"
DIR="build"
IMAGE="latte-http11probe:$(shasum -a 256 "${DOCKERFILE}" | cut -c1-12)"

if ! command -v docker > /dev/null; then
  echo "docker is not installed. The Http11Probe conformance suite runs in a Docker container." >&2
  exit 1
fi

if ! docker info > /dev/null 2>&1; then
  echo "The Docker daemon is not running. The Http11Probe conformance suite runs in a Docker container." >&2
  exit 1
fi

mkdir -p "${DIR}"

if docker image inspect "${IMAGE}" > /dev/null 2>&1; then
  echo "Http11Probe image already present as ${IMAGE}"
else
  echo "Building ${IMAGE}"
  # The Dockerfile is the whole build context: it downloads the probe source itself.
  docker build -t "${IMAGE}" - < "${DOCKERFILE}"
fi

echo "${IMAGE}" > "${DIR}/http11probe-image.txt"
