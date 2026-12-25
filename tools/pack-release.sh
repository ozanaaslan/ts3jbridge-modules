#!/usr/bin/env bash
# Signs the modules and makes the files of a release, with the descriptions in which "Check for updates" looks:
#   tools/pack-release.sh <jars from Windows> <jars from Linux> <new folder>
# KEPT may be a folder with files of the version before, for modules that did not change.
# RELEASE_TOOL is tools/Release.java of ts3jbridge, KEY the file author.p12, TS3JBRIDGE_KEY_PASSWORD its password.
set -euo pipefail
windows=$1; linux=$2; to=$3
tool=${RELEASE_TOOL:-../ts3jbridge/tools/Release.java}
[ -s "${KEY:-}" ] || { echo "KEY has to be the file author.p12. Unsigned modules could never be updated, so there is no release without it." >&2; exit 1; }
java=${JAVA_HOME:+$JAVA_HOME/bin/}
mkdir "$to"
for jar in "$windows"/*.jar; do
  m=$(basename "$jar" .jar)
  if [ -n "${KEPT:-}" ] && [ -e "$KEPT/$m.json" ]; then # not changed: the signed files of the version before
    for f in "$m.jar" "$m-windows.jar" "$m-linux.jar" "$m.json"; do [ ! -e "$KEPT/$f" ] || cp "$KEPT/$f" "$to/"; done
    continue
  fi
  case $m in
    video|spotify) # these contain programs for one system
      cp "$jar" "$to/$m-windows.jar"; cp "$linux/$m.jar" "$to/$m-linux.jar"
      "${java}java" "$tool" "windows=$to/$m-windows.jar" "linux=$to/$m-linux.jar" --key "$KEY" ;;
    *)
      cp "$jar" "$to/"
      "${java}java" "$tool" "$to/$m.jar" --key "$KEY" ;;
  esac
done
for system in windows linux; do # the same signed files, all at once
  all=$(mktemp -d)
  for jar in "$to"/*.jar; do
    m=$(basename "$jar" .jar)
    case $m in *-windows|*-linux) [ "${m##*-}" = $system ] || continue; m=${m%-*} ;; esac
    cp "$jar" "$all/$m.jar"
  done
  "${java}jar" --create --no-manifest --file "$to/modules-$system.zip" -C "$all" .
  rm -r "$all"
done
