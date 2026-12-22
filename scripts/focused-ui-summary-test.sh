#!/usr/bin/env bash
# Exercise the actual runner and actual flake-retry helper without a device.
set -euo pipefail
python3 "$(dirname "$0")/focused-ui-summary-test.py"
