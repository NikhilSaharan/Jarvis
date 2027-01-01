#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../android"
if [ -x "./gradlew" ]; then
  ./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon
else
  gradle testDebugUnitTest lintDebug assembleDebug --no-daemon
fi
