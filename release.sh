#!/usr/bin/env bash
# Tests, builds and publishes the version set in app/build.gradle.kts. Phones then offer it as an update.
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-/c/Program Files/Android/Android Studio/jbr}"
code=$(grep -oP 'versionCode = \K\d+' app/build.gradle.kts)
name=$(grep -oP 'versionName = "\K[^"]+' app/build.gradle.kts)
[ -z "$(git status --porcelain)" ] || { echo "Commit your changes first."; exit 1; }
python -m unittest discover -s pc-tools
# In separate processes, because one process doing both can run out of memory on a small PC.
./gradlew testDebugUnitTest
./gradlew --stop
./gradlew assembleRelease
mkdir -p build/release
cp app/build/outputs/apk/release/app-release.apk build/release/PhotoRescue.apk
hash=$(sha256sum build/release/PhotoRescue.apk | cut -d' ' -f1)
printf '{"versionCode": %s, "versionName": "%s", "sha256": "%s"}\n' "$code" "$name" "$hash" > build/release/version.json
git push origin HEAD
gh release create "v$name" build/release/PhotoRescue.apk build/release/version.json --target "$(git rev-parse HEAD)" --title "Photo Rescue $name" --notes "${1:-}"
