#!/bin/bash
# What an app in apksim's ordinary sandbox may read in the home folder (macOS only: the launcher's sandbox-exec
# profile, through APKSIM_SANDBOX_TEST): apksim's own folders, user fonts, APK files and what the launch names, and
# nothing else: not a dot folder where another tool keeps a login, not a project's files, not the folder's listing.
# A path's metadata stays readable (resolving a path stats the folders above it).
# Stand-ins for an install and a temporary HOME; every file read here is made here.
set -euo pipefail
[[ "$(uname -s)" == Darwin ]] || { echo "check-sandbox-reads: macOS only, skipped"; exit 0; }
cd "$(dirname "$0")/.."
T="$(cd "$(mktemp -d)" && pwd -P)"
trap 'rm -rf "$T"' EXIT
export HOME="$T/home"
unset APKSIM_HOME APKSIM_NO_PIN APKSIM_SANDBOXED APKSIM_NOCACHE ANDROID_HOME ANDROID_SDK_ROOT APKSIM_GLES_DIR APKSIM_SKINS_DIR APKSIM_SKINS
fails=0
check() { if [[ "$2" == *"$3"* ]]; then echo "ok   $1"; else echo "FAIL $1: wanted '$3' in: $2"; fails=1; fi; }

INST="$T/Caskroom/apksim/9.9.9/apksim-9.9.9-macos-arm64"
mkdir -p "$INST/scripts" "$INST/work/runtime/lib" "$INST/work/lib"
cp apksim "$INST/"; cp scripts/use.sh "$INST/scripts/"
printf '#!/bin/sh\n' > "$INST/work/runtime/apksim-client"; chmod +x "$INST/work/runtime/apksim-client"
: > "$INST/work/runtime/lib/stand-in.jar"; : > "$INST/work/apksim.jar"; echo 9.9.9 > "$INST/work/release"
rm -f "${TMPDIR:-/tmp}"/apksim-rt-"$(printf '%s' "$INST" | shasum | cut -c1-12)"
STATE="$HOME/Library/Application Support/apksim"
mkdir -p "$STATE" "$HOME/.tool" "$HOME/project/build" "$HOME/Library/Fonts" "$HOME/Library/Mail" "$HOME/Downloads" \
  "$HOME/.apksim/skins" "$HOME/.apksim/run" "$HOME/seeds" "$HOME/Desktop"
for F in "$STATE/kept" "$HOME/.tool/login" "$HOME/.profile" "$HOME/project/notes.txt" "$HOME/project/build/app.apk" \
    "$HOME/Library/Fonts/a.ttf" "$HOME/Library/Mail/box" "$HOME/Downloads/other.apk" "$HOME/Downloads/other.txt" \
    "$HOME/.apksim/skins/a.json" "$HOME/.apksim/run/x" "$HOME/seeds/data.bin" "$HOME/seeds/other.bin" "$HOME/Desktop/shot.png" "$INST/work/kept"; do
  echo dummy > "$F"
done

# Each pair: a label, then a command run inside the sandbox; "read" when it got through.
inside() {
  local script=""
  while [[ "$1" != -- ]]; do script+="if ( $2 ) >/dev/null 2>&1; then echo \"$1: read\"; else echo \"$1: refused\"; fi
"; shift 2; done
  shift
  APKSIM_STANDBY=0 APKSIM_SANDBOX_TEST="$script" "$INST/apksim" "$@" 2>&1 || true
}

out="$(inside \
  state "cat \"$STATE/kept\"" \
  install "cat \"$INST/work/kept\"" \
  apk "cat \"$HOME/project/build/app.apk\"" \
  otherapk "cat \"$HOME/Downloads/other.apk\"" \
  fonts "cat \"$HOME/Library/Fonts/a.ttf\"" \
  skins "cat \"$HOME/.apksim/skins/a.json\"" \
  otherstate "cat \"$HOME/.apksim/run/x\"" \
  named "cat \"$HOME/seeds/data.bin\"" \
  stat "test -f \"$HOME/.tool/login\"" \
  dotfolder "cat \"$HOME/.tool/login\"" \
  dotfile "cat \"$HOME/.profile\"" \
  project "cat \"$HOME/project/notes.txt\"" \
  library "cat \"$HOME/Library/Mail/box\"" \
  download "cat \"$HOME/Downloads/other.txt\"" \
  sibling "cat \"$HOME/seeds/other.bin\"" \
  listing "ls \"$HOME\"" \
  dotlisting "ls \"$HOME/.tool\"" \
  -- --network-inspect-rules "$HOME/seeds/data.bin" "$HOME/project/build/app.apk")"
check "the state folder is read" "$out" "state: read"
check "the install's folder is read" "$out" "install: read"
check "the launch's APK is read" "$out" "apk: read"
check "another APK is read (a standby takes a launch whose APK it could not know)" "$out" "otherapk: read"
check "user fonts are read" "$out" "fonts: read"
check "the skin store is read" "$out" "skins: read"
check "the rest of that folder (another CLI's) is not" "$out" "otherstate: refused"
check "a file an option names is read" "$out" "named: read"
check "a path's metadata is read" "$out" "stat: read"
check "another tool's dot folder is not read" "$out" "dotfolder: refused"
check "a dot file is not" "$out" "dotfile: refused"
check "a project's file is not" "$out" "project: refused"
check "the rest of ~/Library is not" "$out" "library: refused"
check "a download is not" "$out" "download: refused"
check "the file beside a named one is not" "$out" "sibling: refused"
check "the home folder is not listed" "$out" "listing: refused"
check "nor a dot folder" "$out" "dotlisting: refused"

# A named folder is read, but naming a private folder does not open it; a named file there is read.
out="$(inside \
  folder "cat \"$HOME/seeds/other.bin\"" \
  -- --replay-dir "$HOME/seeds" "$HOME/project/build/app.apk")"
check "a folder an option names is read" "$out" "folder: read"

out="$(inside \
  desktop "cat \"$HOME/Desktop/shot.png\"" \
  -- --replay-dir "$HOME/Desktop" "$HOME/project/build/app.apk")"
check "naming a private folder does not open it" "$out" "desktop: refused"

# A path given relative to the working folder is named too, and --netrc opens ~/.netrc, which is closed without it.
echo dummy > "$HOME/.netrc"
out="$(cd "$HOME/seeds" && inside \
  relative "cat \"$HOME/seeds/data.bin\"" \
  netrc "cat \"$HOME/.netrc\"" \
  -- --network-inspect-rules data.bin --netrc "$HOME/project/build/app.apk")"
check "a file named by a relative path is read" "$out" "relative: read"
check "--netrc opens ~/.netrc" "$out" "netrc: read"
out="$(inside netrc "cat \"$HOME/.netrc\"" -- "$HOME/project/build/app.apk")"
check "~/.netrc is closed without it" "$out" "netrc: refused"
# A file an option writes may be read back.
out="$(inside \
  trace "echo x > \"$HOME/seeds/out.trace\" && cat \"$HOME/seeds/out.trace\"" \
  -- --trace "$HOME/seeds/out.trace" "$HOME/project/build/app.apk")"
check "a file an option writes is read back" "$out" "trace: read"

# A standby's profile was written before the launch it takes: a launch whose only file in the home folder is its APK
# is handed to one, and a launch that names another file there goes cold.
printf '#!/bin/sh\necho handed-off\n' > "$INST/work/runtime/apksim-client"
out="$(APKSIM_COLD_WHY_LOG=1 "$INST/apksim" "$HOME/project/build/app.apk" 2>&1 || true)"
check "an APK in the home folder is handed to a standby" "$out" "handed-off"
out="$(APKSIM_COLD_WHY_LOG=1 "$INST/apksim" --network-inspect-rules "$HOME/seeds/data.bin" "$HOME/project/build/app.apk" 2>&1 < /dev/null || true)"
check "a launch naming another file there goes cold" "$out" "in the home folder, which a standby's sandbox does not open"
exit $fails
