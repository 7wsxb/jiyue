#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
cd "$here/../.."
./gradlew --offline :app:compileJiyueTts
python3 -B "$here/preview/prepare.py"
./gradlew -p other/build/app/jiyue-tts/preview --offline :app:testDebugUnitTest :app:assembleDebug
python3 -B "$here/preview/prepare.py" --verify
