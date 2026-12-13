#!/usr/bin/env bash
# Run the Jarvis app's JVM unit tests (app/src/test) WITHOUT the Android SDK or Gradle.
#
# The tested sources are plain Kotlin; the only Android API they touch is android.util.Log,
# which gets a tiny stand-in here (Gradle's unitTests.returnDefaultValues does the same job).
# Downloads kotlinc and the test jars from GitHub / Maven Central into a cache directory.
#
# Usage: jarvis-android/scripts/run-jvm-unit-tests.sh [cache-dir]   (default: ~/.cache/jarvis-jvm-tests)
# CI runs this script (.github/workflows/ci.yml, job android-unit).
set -euo pipefail

KOTLIN_VERSION="1.9.22"   # matches kotlin-gradle-plugin in jarvis-android/build.gradle
CACHE="${1:-${HOME}/.cache/jarvis-jvm-tests}"
APP="$(cd "$(dirname "${BASH_SOURCE[0]}")/../app/src" && pwd)"
MAIN="$APP/main/java/com/d6/jarvis"
TEST="$APP/test/java/com/d6/jarvis"
# Repo root: the contract tests read <repo>/contracts/*.json, and the end-to-end test starts
# pixel-edge-server/pixel-agent-v2/server.py (needs python3; skipped when it's missing).
REPO="$(cd "$APP/../../.." && pwd)"

# Sources under unit test. Add a file here when a new test needs it; it must not import
# android.* (other than android.util.Log), androidx.* or MediaPipe.
SOURCES=(BackendRouter Backoff BoundedAsyncRunner ChatRequest ClientWatch GatewayClient GatewayConfig GatewayHealthMonitor GatewayProtocol HealthReport HttpApiServer LocalModel ModelSlot NetworkSnapshot PowerGuard ReconnectLoop RequestGuard ServiceLifecycle TelegramAccess)

M=https://repo1.maven.org/maven2
JARS=(
  "junit/junit/4.13.2/junit-4.13.2.jar"
  "org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar"
  "com/squareup/okhttp3/okhttp/4.12.0/okhttp-4.12.0.jar"
  "com/squareup/okhttp3/mockwebserver/4.12.0/mockwebserver-4.12.0.jar"
  "com/squareup/okio/okio-jvm/3.6.0/okio-jvm-3.6.0.jar"
  "org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.7.3/kotlinx-coroutines-core-jvm-1.7.3.jar"
  "org/jetbrains/kotlinx/kotlinx-coroutines-test-jvm/1.7.3/kotlinx-coroutines-test-jvm-1.7.3.jar"
  "org/json/json/20240303/json-20240303.jar"
  "org/nanohttpd/nanohttpd/2.3.1/nanohttpd-2.3.1.jar"
)

mkdir -p "$CACHE/jars"
fetch() { [ -s "$2" ] || curl -sSfL --retry 5 --retry-delay 15 -o "$2" "$1"; }

KOTLINC="$CACHE/kotlinc-$KOTLIN_VERSION"
if [ ! -x "$KOTLINC/bin/kotlinc" ]; then
  fetch "https://github.com/JetBrains/kotlin/releases/download/v$KOTLIN_VERSION/kotlin-compiler-$KOTLIN_VERSION.zip" "$CACHE/kotlinc.zip"
  rm -rf "$CACHE/kotlinc" && unzip -q "$CACHE/kotlinc.zip" -d "$CACHE" && mv "$CACHE/kotlinc" "$KOTLINC"
fi

CP=""
for j in "${JARS[@]}"; do
  f="$CACHE/jars/$(basename "$j")"
  fetch "$M/$j" "$f"
  CP="$CP:$f"
done

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# android.util.Log stand-in: prints to stderr.
mkdir -p "$WORK/stub/android/util"
cat > "$WORK/stub/android/util/Log.java" <<'JAVA'
package android.util;
public final class Log {
    private static int p(String l, String t, String m) { System.err.println(l + "/" + t + ": " + m); return 0; }
    public static int v(String t, String m) { return p("V", t, m); }
    public static int d(String t, String m) { return p("D", t, m); }
    public static int i(String t, String m) { return p("I", t, m); }
    public static int w(String t, String m) { return p("W", t, m); }
    public static int w(String t, String m, Throwable e) { return p("W", t, m + " " + e); }
    public static int e(String t, String m) { return p("E", t, m); }
    public static int e(String t, String m, Throwable e) { return p("E", t, m + " " + e); }
}
JAVA
javac -d "$WORK/stub/out" "$WORK/stub/android/util/Log.java"
CP="$WORK/stub/out$CP"

SRC=()
for s in "${SOURCES[@]}"; do SRC+=("$MAIN/$s.kt"); done
"$KOTLINC/bin/kotlinc" "${SRC[@]}" "$TEST"/*.kt -cp "$CP" -d "$WORK/out" 2>&1 | grep -v '^warning:' || true
[ -d "$WORK/out/com" ] || { echo "compile failed" >&2; exit 1; }

CLASSES=()
for t in "$TEST"/*Test.kt; do CLASSES+=("com.d6.jarvis.$(basename "$t" .kt)"); done
# JVM_TESTS="PowerGuardTest ModelSlotTest" runs just those classes.
if [ -n "${JVM_TESTS:-}" ]; then
  CLASSES=()
  for c in $JVM_TESTS; do CLASSES+=("com.d6.jarvis.$c"); done
fi
java -Djarvis.repoRoot="$REPO" -cp "$WORK/out:$CP:$KOTLINC/lib/kotlin-stdlib.jar" org.junit.runner.JUnitCore "${CLASSES[@]}" 2>&1 \
  | grep -vE '^[VDIWE]/'
exit "${PIPESTATUS[0]}"
