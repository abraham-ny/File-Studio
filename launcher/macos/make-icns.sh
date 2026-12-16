#!/bin/sh
# Builds filestudio.icns from the master PNG. Needs macOS (iconutil). Run by the release workflow and by Build.java.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
src="$here/../icons/filestudio-1024.png"
out="${1:-$here/filestudio.icns}"
set_dir=$(mktemp -d)/FileStudio.iconset
mkdir -p "$set_dir"
for s in 16 32 128 256 512; do
  sips -z $s $s "$src" --out "$set_dir/icon_${s}x${s}.png" >/dev/null
  d=$((s * 2))
  sips -z $d $d "$src" --out "$set_dir/icon_${s}x${s}@2x.png" >/dev/null
done
iconutil -c icns "$set_dir" -o "$out"
echo "wrote $out"
