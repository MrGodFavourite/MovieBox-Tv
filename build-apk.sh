#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/android-tv"
if [ -x "./gradlew" ]; then
    ./gradlew assembleRelease --stacktrace
else
    gradle assembleRelease --stacktrace
fi
