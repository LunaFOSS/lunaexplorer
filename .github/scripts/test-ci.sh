#!/usr/bin/env bash
set -euo pipefail
scripts=$(realpath "$(dirname "$0")")
bash "$scripts/test-ci-downloads.sh"
