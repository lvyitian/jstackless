#!/bin/sh
# Compiles the library and its tests and runs every test suite.
# Usage: ./build.sh [path-to-jdk]
set -e
cd "$(dirname "$0")"

if [ -n "$1" ]; then
    JAVAC="$1/bin/javac"
    JAVA="$1/bin/java"
elif [ -n "$JAVA_HOME" ]; then
    JAVAC="$JAVA_HOME/bin/javac"
    JAVA="$JAVA_HOME/bin/java"
else
    JAVAC=javac
    JAVA=java
fi

# unsafe-accessor: the trusted lookup and the unchecked setAccessible every bridge goes through
DEPS="lib/unsafe-accessor-1.7.0.jar"
if [ ! -f "$DEPS" ]; then
    echo "missing $DEPS - see lib/NOTICE.md" >&2
    exit 1
fi

rm -rf out
mkdir -p out
SOURCES=$(find src/main/java src/test/java -name '*.java')

# --release 8 keeps the bytecode at Java 8 on newer JDKs; Java 8's javac does not know the
# flag, so fall back to a plain compile (which reports any real error)
if ! "$JAVAC" -nowarn --release 8 -cp "$DEPS" -d out $SOURCES 2>/dev/null; then
    "$JAVAC" -nowarn -cp "$DEPS" -d out $SOURCES
fi

CP="out:$DEPS"

echo
echo "== stackless.test.WriterSmoke"
"$JAVA" -cp "$CP" stackless.test.WriterSmoke

echo
echo "== stackless.test.SelfTest"
"$JAVA" -cp "$CP" stackless.test.SelfTest

echo
echo "== stackless.test.GeneratedCoroutines"
"$JAVA" -cp "$CP" stackless.test.GeneratedCoroutines

echo
echo "== stackless.test.AccessBypass"
"$JAVA" -cp "$CP" stackless.test.AccessBypass

echo
echo "== stackless.test.FinalModifiers"
"$JAVA" -cp "$CP" stackless.test.FinalModifiers

echo
echo "== stackless.test.SubclassTemplates"
"$JAVA" -cp "$CP" stackless.test.SubclassTemplates
