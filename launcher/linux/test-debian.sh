#!/usr/bin/env bash
# Installs the .deb in a clean Debian container with apt (so that its dependencies must exist in that release) and checks that the
# JavaFX libraries find everything they load. Usage: test-debian.sh FILE.deb [IMAGE]   (default image: debian:13)
set -euo pipefail
deb="$(realpath "$1")"
image="${2:-debian:13}"
docker run --rm -v "$deb:/pkg/filestudio.deb:ro" "$image" bash -euc '
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -qq
  # Headless images lack the folders that the menu integration writes to (a desktop always has them).
  mkdir -p /usr/share/desktop-directories /usr/share/applications
  apt-get install -y -qq --no-install-recommends /pkg/filestudio.deb
  dpkg -s filestudio | grep -q "Status: install ok installed"
  test -x /opt/filestudio/bin/FileStudio
  missing=""
  while IFS= read -r lib; do
    out="$(ldd "$lib" 2>&1 | grep "not found" || true)"
    if [ -n "$out" ]; then missing="$missing\n$lib:\n$out"; fi
  done < <(find /opt/filestudio -type f \( -name "libglass*.so" -o -name "libprism*.so" -o -name "libjavafx*.so" \))
  if [ -n "$missing" ]; then printf "Libraries that cannot be found:%b\n" "$missing"; exit 1; fi
  echo "Installed and every JavaFX library resolves on $(. /etc/os-release; echo "$PRETTY_NAME")"
'
