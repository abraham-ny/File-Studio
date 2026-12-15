#!/bin/sh
# Install, start, upgrade and uninstall test for the .deb. Run on a disposable Debian/Ubuntu machine or CI runner
# (it installs and removes a package). Needs root or sudo, dpkg-deb, and xvfb-run for the start-up check.
#
#   launcher/linux/test-install.sh out/installers/FileStudio-X-linux-amd64.deb
#
# What it checks:
#   1. the package installs and puts the launcher, runtime, modules, updater and a menu entry in place;
#   2. the application starts (still running after SMOKE_SECONDS) and copies its modules into the data folder;
#   3. installing a newer build over it replaces the program, keeps the person's data, and the data folder's modules
#      are refreshed from the new build at the next start;
#   4. removing the package removes the program and leaves the person's data alone.
set -eu

deb=${1:?usage: test-install.sh FILE.deb}
SMOKE_SECONDS=${SMOKE_SECONDS:-25}
SUDO=""
[ "$(id -u)" -eq 0 ] || SUDO="sudo"

work=$(mktemp -d)
home="$work/data"
mkdir -p "$home"
fail() { echo "FAIL: $*" >&2; exit 1; }
ok() { echo "ok: $*"; }

# Starts the installed application for a while. Exit status 124 from timeout means it was still running.
smoke() {
  set +e
  FILESTUDIO_HOME="$home" timeout "$SMOKE_SECONDS" xvfb-run -a /opt/filestudio/bin/FileStudio >"$work/run.log" 2>&1
  code=$?
  set -e
  [ "$code" -eq 124 ] || { cat "$work/run.log" >&2; fail "the application did not keep running (exit $code)"; }
}

pkg=$(dpkg-deb -f "$deb" Package)
version=$(dpkg-deb -f "$deb" Version)
echo "Testing $pkg $version"

# 1. install
# jpackage's post-install script registers the menu entry with xdg-desktop-menu, which fails on a machine with no desktop
# menu folders at all (a headless CI runner or container). A real desktop has them; create them here so the test can run.
if [ ! -d /usr/share/desktop-directories ]; then
  $SUDO mkdir -p /usr/share/desktop-directories
  echo "note: created /usr/share/desktop-directories (headless machine)"
fi
$SUDO dpkg -i "$deb" >"$work/dpkg.log" 2>&1 || { cat "$work/dpkg.log" >&2; fail "dpkg -i failed"; }
[ -x /opt/filestudio/bin/FileStudio ] || fail "launcher missing"
[ -x /opt/filestudio/lib/runtime/bin/java ] || fail "the runtime has no bin/java (Java modules need it)"
[ -x /opt/filestudio/lib/app/updater/updater ] || fail "updater missing or not executable"
[ -x /opt/filestudio/lib/app/modules/bulk-renamer/bulk-renamer ] || fail "a module binary is missing or not executable"
[ -f /opt/filestudio/lib/app/modules/archive-manager/archive-manager.jar ] || fail "the Java module is missing"
ls /opt/filestudio/lib/*.desktop >/dev/null 2>&1 || fail "no desktop entry"
ok "installed"

# 2. start
smoke
[ -f "$home/modules/bulk-renamer/module.json" ] || fail "modules were not copied into the data folder"
[ -x "$home/modules/bulk-renamer/bulk-renamer" ] || fail "the copied module is not executable"
[ -f "$home/filestudio.db" ] || fail "no database was created"
ok "starts and copies its modules to the data folder"

# a person's own data and a module update must survive an upgrade
echo keep >"$home/my-notes.txt"
mkdir -p "$home/modules/bulk-renamer/versions/9.9.9"
echo '{"version":"9.9.9"}' >"$home/modules/bulk-renamer/current.json"

# 3. upgrade: repack the same package as a newer build whose bundled bulk-renamer has a newer version
tree="$work/newer"
dpkg-deb -R "$deb" "$tree"
mod="$tree/opt/filestudio/lib/app/modules/bulk-renamer/module.json"
[ -f "$mod" ] || fail "cannot find module.json inside the package"
sed -i 's/"version": *"[0-9.]*"/"version":"9.9.10"/' "$mod"
sed -i "s/^Version: .*/Version: 99.0.0/" "$tree/DEBIAN/control"
dpkg-deb --root-owner-group -b "$tree" "$work/newer.deb" >/dev/null
$SUDO dpkg -i "$work/newer.deb" >"$work/dpkg2.log" 2>&1 || { cat "$work/dpkg2.log" >&2; fail "upgrade failed"; }
[ "$(dpkg-query -W -f='${Version}' "$pkg")" = "99.0.0" ] || fail "the package was not upgraded"
grep -q '"version":"9.9.10"' /opt/filestudio/lib/app/modules/bulk-renamer/module.json || fail "the program files were not replaced"
[ "$(cat "$home/my-notes.txt")" = "keep" ] || fail "the person's data changed"
ok "upgrade keeps the person's data"
smoke
grep -q '9.9.10' "$home/modules/bulk-renamer/module.json" || fail "the data folder's module was not refreshed after the upgrade"
[ -f "$home/modules/bulk-renamer/versions/9.9.9/../../current.json" ] || fail "the updater's files were removed"
ok "modules are refreshed after an upgrade, the updater's files are kept"

# 4. uninstall
$SUDO dpkg -r "$pkg" >"$work/dpkg3.log" 2>&1 || { cat "$work/dpkg3.log" >&2; fail "removal failed"; }
[ ! -e /opt/filestudio/bin/FileStudio ] || fail "the launcher is still there"
[ ! -d /opt/filestudio ] || fail "/opt/filestudio was not removed"
[ "$(cat "$home/my-notes.txt")" = "keep" ] || fail "uninstall touched the person's data"
ok "uninstall removes the program and leaves the person's data"

rm -rf "$work"
echo "ALL CHECKS PASSED"
