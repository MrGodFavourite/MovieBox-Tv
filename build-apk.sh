#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/android-tv"
gradle assembleRelease --no-daemon
ls -lh app/build/outputs/apk/release/*.apk
