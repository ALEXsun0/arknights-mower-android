#!/usr/bin/env bash
set -euo pipefail

manifest="$(dirname "$0")/sdks.sha256"
mkdir -p "$1"
while read -r digest jar; do
  target="$1/$jar"
  if [[ -f "$target" ]] && echo "$digest  $target" | sha256sum -c -; then
    continue
  fi

  version=${jar#android-all-instrumented-}
  path="org/robolectric/android-all-instrumented/${version%.jar}/$jar"
  for repo in https://maven-central.storage-download.googleapis.com/maven2 https://repo.maven.apache.org/maven2; do
    if curl -fsSL --retry 2 --retry-max-time 60 --connect-timeout 10 --max-time 120 "$repo/$path" -o "$target.part" &&
       echo "$digest  $target.part" | sha256sum -c -; then
      mv "$target.part" "$target"
      continue 2
    fi
  done
  echo "Failed to obtain a verified copy of $jar" >&2
  exit 1
done < "$manifest"
