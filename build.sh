#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")" && pwd)"
BUILD_DIR="$ROOT_DIR/build"
MAIN_CLASSES="$BUILD_DIR/classes/main"
TEST_CLASSES="$BUILD_DIR/classes/test"
DIST_DIR="$ROOT_DIR/dist"
JAR_OUT="$DIST_DIR/pg-entra-jdbc-plugin.jar"

# Locate a local PostgreSQL JDBC driver JAR for compile-only classpath
PGJDBC_JAR="${PGJDBC_JAR:-}"
if [ -z "$PGJDBC_JAR" ]; then
  PGJDBC_JAR="$(find \
    "$HOME/Library/Application Support/JetBrains" \
    "$HOME/.m2" \
    "$HOME/.gradle" \
    -name 'postgresql-42.*.jar' 2>/dev/null | sort -V | tail -n 1 || true)"
fi

if [ -z "$PGJDBC_JAR" ] || [ ! -f "$PGJDBC_JAR" ]; then
  echo "ERROR: Could not find postgresql-42.*.jar locally." >&2
  echo "Pass PGJDBC_JAR=/path/to/postgresql-42.x.x.jar ./build.sh" >&2
  exit 1
fi

echo "Using pgjdbc: $PGJDBC_JAR"
rm -rf "$BUILD_DIR" "$DIST_DIR"
mkdir -p "$MAIN_CLASSES" "$TEST_CLASSES" "$DIST_DIR"

echo "Compiling main classes (Java 11 bytecode)..."
javac --release 11 \
  -cp "$PGJDBC_JAR" \
  -d "$MAIN_CLASSES" \
  "$ROOT_DIR/src/main/java/com/rockmkd/pgentra/AzCliAuthPlugin.java"

echo "Packaging $JAR_OUT..."
jar cf "$JAR_OUT" -C "$MAIN_CLASSES" .

echo "Compiling and running tests..."
javac --release 11 \
  -cp "$PGJDBC_JAR:$JAR_OUT" \
  -d "$TEST_CLASSES" \
  "$ROOT_DIR/src/test/java/com/rockmkd/pgentra/AzCliAuthPluginTest.java"

java -Xss256k -cp "$PGJDBC_JAR:$JAR_OUT:$TEST_CLASSES" com.rockmkd.pgentra.AzCliAuthPluginTest

echo ""
echo "Built successfully: $JAR_OUT ($(wc -c < "$JAR_OUT" | tr -d ' ') bytes)"
