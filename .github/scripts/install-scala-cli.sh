#!/usr/bin/env bash
# Installs the Scala CLI launcher from GitHub releases and adds it to the PATH of the next steps. Unlike
# VirtusLab/scala-cli-setup, doesn't resolve anything from Maven Central (which rate-limits CI runners).
set -euo pipefail

VERSION=1.19.0

dir="$RUNNER_TEMP/scala-cli"
mkdir -p "$dir"
curl -fsSL --retry 3 "https://github.com/VirtusLab/scala-cli/releases/download/v$VERSION/scala-cli-x86_64-pc-linux.gz" \
  | gzip -d > "$dir/scala-cli"
chmod +x "$dir/scala-cli"
echo "$dir" >> "$GITHUB_PATH"
"$dir/scala-cli" version
