#!/bin/bash
# Does a freshly-scaffolded project pass its own first `./gradlew build`?
#
# `ppl create` promises a project that is ready to build. That promise is not obvious: the Kotlin
# scaffold applies Spotless with ktfmt over `src/**/*.kt`, and `spotlessCheck` runs as part of
# `check` — so a generated source file that is one space off its formatter fails the build of a
# project the user was just told was ready. The Java scaffold has no such gate but does have to
# resolve every coordinate it emits, including (or deliberately excluding) MockBukkit.
#
# Deliberately not part of the real-server smoke test: nothing here boots Paper, so it needs no
# JDK 25 and no server download, and a formatting break should not be reported as a Paper problem.
#
# Usage: .github/scripts/scaffold-build.sh <java|kotlin> [paper-version]

set -euo pipefail

LANGUAGE="${1:?usage: scaffold-build.sh <java|kotlin> [paper-version]}"
PAPER_VERSION="${2:-${SCAFFOLD_PAPER_VERSION:-26.2}}"

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT

case "$LANGUAGE" in
  java) LANG_FLAG=() ;;
  kotlin) LANG_FLAG=(--kotlin) ;;
  *) echo "FAIL: unknown language '$LANGUAGE' (expected java or kotlin)"; exit 1 ;;
esac

echo "==> Building CLI fat JAR and publishing the Gradle plugin to mavenLocal..."
# The scaffold applies the dev.paperplane plugin and resolves it from mavenLocal; a fresh runner
# has an empty one, so publish it or the generated build fails on plugin resolution alone.
"$REPO_ROOT/gradlew" :cli:shadowJar :gradle-plugin:publishToMavenLocal

echo "==> Scaffolding a $LANGUAGE project (Paper: $PAPER_VERSION)..."
cd "$WORK_DIR"
"$REPO_ROOT/ppl" create scaffoldtest -n ScaffoldTest -a ci --paper "$PAPER_VERSION" "${LANG_FLAG[@]}"
cd "$WORK_DIR/scaffoldtest"

echo "==> Running the scaffolded project's own build..."
# `build`, not `assemble`: `check` is where spotlessCheck and the generated test live, and both are
# things `ppl create` emitted and is therefore answerable for.
if ! ./gradlew build --no-daemon; then
  echo
  echo "FAIL: a freshly-scaffolded $LANGUAGE project does not pass its own first build."
  echo "Generated build file:"
  sed 's/^/    /' build.gradle.kts
  exit 1
fi

echo "PASS: the $LANGUAGE scaffold builds clean."
