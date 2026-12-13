#!/usr/bin/env bash
set -euo pipefail
echo "JAVA_HOME=$JAVA_HOME_21_X64" >>"$GITHUB_ENV"
echo "$JAVA_HOME_21_X64/bin" >>"$GITHUB_PATH"
cd "$RUNNER_TEMP"
url=https://github.com/mobile-dev-inc/Maestro/releases/download/cli-2.12.0/maestro.zip
curl -fsSL --retry 3 "$url" -o maestro.zip || gh release download cli-2.12.0 -R mobile-dev-inc/Maestro -p maestro.zip --clobber
gh api repos/mobile-dev-inc/Maestro/releases/tags/cli-2.12.0 >release.json
hash=$(jq -er '.assets[]|select(.name=="maestro.zip")|.digest|select(test("^sha256:[0-9a-f]{64}$"))' release.json)
echo "${hash#sha256:}  maestro.zip" | sha256sum -c -
unzip -qo maestro.zip
chmod +x maestro/bin/maestro
echo "$RUNNER_TEMP/maestro/bin" >>"$GITHUB_PATH"
