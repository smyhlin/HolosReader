#!/usr/bin/env bash
set -euo pipefail

logs="${RUNNER_TEMP:?}/holos-android"
mkdir -p "$logs"
adb install -t app/build/outputs/apk/diagnostic/app-diagnostic.apk
adb install -t app/build/outputs/apk/androidTest/diagnostic/app-diagnostic-androidTest.apk

for case_name in "$@"; do
    log="$logs/${case_name#*#}.txt"
    timeout 120 adb shell am instrument -w -r -e testFilter "$case_name" \
        com.holos.reader.diagnostic.test/com.holos.reader.test.RegressionInstrumentation | tr -d '\r' | tee "$log"
    grep -q '^OK (1 tests)$' "$log"
    grep -q '^INSTRUMENTATION_CODE: -1$' "$log"
done
