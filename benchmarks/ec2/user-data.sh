#!/usr/bin/env bash

#
# Copyright (c) 2026, The Latte Project
#
# Licensed under the MIT License. See LICENSE in the project root for full license text.
#
# Runs once as root at first boot. main.tf renders it as a template, so a dollar sign followed by a brace is a template
# value, not a shell variable; keep shell variables out of this file.
#

set -euo pipefail

# Cost guard: power off after the lifetime limit. The instance is set to terminate on shutdown.
shutdown -h +${max_lifetime_minutes}

# The load generators and the tools run-benchmarks.sh calls. The JDK and Latte are per-user installs, done by
# remote-run.sh.
export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y --no-install-recommends ca-certificates curl git jq lsof wrk

# h2load is built from source. Ubuntu 24.04 packages nghttp2 1.59.0, and h2load reports median, p95 and p99 latency only
# from 1.69.0. This is the version Homebrew installs, so local and EC2 runs use the same load generator. The build needs
# a C++23 compiler, which on this release is g++-14.
apt-get install -y --no-install-recommends g++-14 libc-ares-dev libev-dev libssl-dev make pkg-config zlib1g-dev
cd /tmp
curl -fsSL -o nghttp2.tar.gz https://github.com/nghttp2/nghttp2/releases/download/v1.71.0/nghttp2-1.71.0.tar.gz
echo "0cdd35ecec77919b4b7b245f87fe8d2216e3d62da854eb0838c594ff058042fc  nghttp2.tar.gz" | sha256sum --check
tar -xzf nghttp2.tar.gz
cd nghttp2-1.71.0
./configure CC=gcc-14 CXX=g++-14 --enable-app --disable-examples --disable-hpack-tools --disable-shared
make -j "$(nproc)"
install -m 755 src/h2load /usr/local/bin/h2load
