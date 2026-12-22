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
apt-get install -y --no-install-recommends ca-certificates curl git jq lsof nghttp2-client wrk
