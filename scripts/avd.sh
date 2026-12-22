#!/bin/bash
# apksim avd install|uninstall|list|status: an AVD that Android Studio's Device Manager lists, with Start and Stop that
# start and stop apksim (issue 878; docs/internals/adb.md "Android Studio's Device Manager"). And apksim emulator: what
# Studio's Start runs, through the shim `install` writes into the AVD's folder (its user-settings.ini `emulatorBinary`).
# Nothing in the SDK, Studio or its settings is written: an apksim AVD is NAME.ini and NAME.avd/ in the AVD folder.
# Usage (from the launcher): avd.sh LAUNCHER install|uninstall|list|status|emulator ...
set -euo pipefail
SELF="${1:?}"; shift
CMD="${1:-}"; [[ $# -gt 0 ]] && shift
ROOT="${BASH_SOURCE[0]%/*}/.."
MIN_EMULATOR=35.6.11  # the emulator package Studio needs to start any AVD (it runs its emulator-check)

die() { echo "apksim avd: $*" >&2; exit 1; }
warn() { echo "apksim avd: warning: $*" >&2; }

# Where Studio and the emulator look for AVDs (sdklib's AbstractAndroidLocations): ANDROID_AVD_HOME, else
# ANDROID_USER_HOME/avd, else ~/.android/avd. USER_HOME is the folder path.rel is relative to.
if [[ -n "${ANDROID_USER_HOME:-}" ]]; then USER_HOME="$ANDROID_USER_HOME"; else USER_HOME="${HOME:?}/.android"; fi
if [[ -n "${ANDROID_AVD_HOME:-}" ]]; then AVD_HOME="$ANDROID_AVD_HOME"; else AVD_HOME="$USER_HOME/avd"; fi
AVD_HOME="${AVD_HOME%/}"
NAME_RE='^[a-zA-Z0-9_][a-zA-Z0-9._-]*$'  # not .x (list's globs skip it), nor -x (an option)
# apksim's own files (the marker, the shim, the empty system image folder) live in NAME.avd/environments/: Studio's
# Wipe Data deletes everything in an AVD's folder but a few names (sdklib's AvdManager.isFoundationalAvdFile: config.ini,
# user-settings.ini, sdcard.img, userdata.img, boot.prop, environment.ini, environments), and that is the one folder.
SUB=environments
# Its first line is the id of the last Wipe Data ("kept" from install: none yet). Studio's Wipe Data deletes it; the start
# that finds it gone writes a new id, and every start passes the id (--avd-wipe), so the runtime erases the app's data
# once per id, however many starts fail before it gets that far (Host.usePersistentDataDir).
KEPT=apksim-app-data
# The devices --device takes by name (Device.java's PRESETS and Fold.java's SPECS; scripts/check-avd.sh compares).
DEVICES=" phone foldable tablet desktop tv watch wear watch-small watch-large auto galaxy-s25 galaxy-s25-plus galaxy-s25-ultra galaxy-a56 pixel-10-pro-fold galaxy-z-fold7 galaxy-z-flip7 galaxy-z-trifold "

# Reads NAME.ini's path= into AVD_PATH and its path.rel= into AVD_REL ("" when there is no NAME.ini or no such line).
read_ini_path() {
  AVD_PATH="" AVD_REL=""
  local l
  [[ -f "$AVD_HOME/$1.ini" ]] || return 0
  while IFS= read -r l || [[ -n "$l" ]]; do
    l="${l%$'\r'}"
    [[ "$l" == path=* ]] && AVD_PATH="${l#path=}"
    [[ "$l" == path.rel=* ]] && AVD_REL="${l#path.rel=}"
  done < "$AVD_HOME/$1.ini"
  return 0
}

# Reads DIR/environments/apksim-avd.conf into C_* (C_MARK=1 when it is apksim's marker).
read_conf() {
  C_MARK="" C_APK="" C_DEVICE="" C_CONFIG="" C_LAUNCHER="" C_VERSION=""
  local l
  [[ -n "$1" && -f "$1/$SUB/apksim-avd.conf" ]] || return 0
  while IFS= read -r l || [[ -n "$l" ]]; do
    case "$l" in
      apksim.avd=1) C_MARK=1 ;;
      apk=*) C_APK="${l#apk=}" ;;
      device=*) C_DEVICE="${l#device=}" ;;
      config=*) C_CONFIG="${l#config=}" ;;
      launcher=*) C_LAUNCHER="${l#launcher=}" ;;
      version=*) C_VERSION="${l#version=}" ;;
    esac
  done < "$1/$SUB/apksim-avd.conf"
  return 0
}

# Whether the pid in DIR's lock file (written at each start, left behind at exit) is alive and still this AVD's
# instance, by its command line (a pid the system has given to something else since is not, another apksim included):
# RUNNING_PID, or "". running_pid DIR NAME. Forks ps only when the pid is alive.
running_pid() {
  RUNNING_PID=""
  local pid="" cmd
  [[ -f "$1/hardware-qemu.ini.lock" ]] || return 0
  { read -r pid < "$1/hardware-qemu.ini.lock"; } 2>/dev/null || true
  # Not this process: a start whose pid happens to be the last one's.
  [[ "$pid" =~ ^[0-9]+$ && "$pid" != "$$" ]] && kill -0 "$pid" 2>/dev/null || return 0
  cmd="$(ps -ww -o command= -p "$pid" 2>/dev/null) " || return 0
  # The shim's and the launcher's words (-avd N, @N, --avd N), then the JVM's or the warm launch's client's property.
  [[ "$cmd" == *apksim* && ( "$cmd" == *"-avd $2 "* || "$cmd" == *"@$2 "* || "$cmd" == *"-Dapksim.avdName=$2 "* ) ]] && RUNNING_PID="$pid"
  return 0
}

# The other NAME.ini that names DIR too (OTHER_INI, or ""): other_registration NAME DIR. Such a folder is not NAME's alone.
other_registration() {
  OTHER_INI=""
  local f n keep="$AVD_PATH"
  for f in "$AVD_HOME"/*.ini "$AVD_HOME"/.[!.]*.ini; do
    [[ -f "$f" ]] || continue
    n="${f##*/}"; n="${n%.ini}"
    [[ "$n" != "$1" ]] || continue
    read_ini_path "$n"
    # sdklib's rule: path= when it is a folder, else path.rel= from the user's Android folder.
    [[ -n "$AVD_REL" && ! -d "$AVD_PATH" && "${AVD_PATH%/}" != "$2" ]] && AVD_PATH="$USER_HOME/$AVD_REL"
    [[ -n "$AVD_PATH" ]] && [[ "${AVD_PATH%/}" == "$2" || "$AVD_PATH" -ef "$2" ]] && OTHER_INI="$n"
  done
  AVD_PATH="$keep"
  return 0
}

# Locks DIR against another start or uninstall, until unlock_avd or this process ends, however it does: the kernel's lock
# on the file fd 9 has open, which perl (macOS has no flock command) takes on this shell's behalf. 1 after 10 s,
# or when the file is no longer DIR's (the AVD was removed, and perhaps installed again, while this waited).
lock_avd() {
  { exec 9>> "$1/apksim-start.lock"; } 2>/dev/null || return 1
  perl -e 'use Fcntl ":flock"; open(F, ">>&=9") or exit 1; alarm 10; flock(F, LOCK_EX) or exit 1;
    my @a = stat(F); my @b = stat($ARGV[0]); exit(@b && $a[0] == $b[0] && $a[1] == $b[1] ? 0 : 1)' "$1/apksim-start.lock" 2>/dev/null
}
unlock_avd() { exec 9>&-; }

# A device the runtime takes (Device.named): one of DEVICES, or a size of at least 160x160 dp at density 0.75-4.
device_ok() {
  local d
  for d in $DEVICES; do [[ "$d" == "$1" ]] && return 0; done
  local num='([0-9]+\.?[0-9]*|\.[0-9]+)' w h den
  if [[ "$1" =~ ^([0-9]{1,5})x([0-9]{1,5})px@${num}dpi$ ]]; then
    w="${BASH_REMATCH[1]}" h="${BASH_REMATCH[2]}" den="${BASH_REMATCH[3]}"
    awk -v w="$w" -v h="$h" -v d="$den" 'BEGIN { d /= 160; exit !(d >= 0.75 && d <= 4 && int(w / d + 0.5) >= 160 && int(h / d + 0.5) >= 160) }'
  elif [[ "$1" =~ ^([0-9]{1,5})x([0-9]{1,5})(@${num})?$ ]]; then
    w="${BASH_REMATCH[1]}" h="${BASH_REMATCH[2]}" den="${BASH_REMATCH[4]:-2}"
    awk -v w="$w" -v h="$h" -v d="$den" 'BEGIN { exit !(d >= 0.75 && d <= 4 && w >= 160 && h >= 160) }'
  else return 1
  fi
}

# The SDK's emulator package revision (from its package.xml, as Studio reads it): EMU_REV, "" when missing.
sdk_root() {
  SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  [[ -z "$SDK" && -d "$HOME/Library/Android/sdk" ]] && SDK="$HOME/Library/Android/sdk"
  return 0
}
emulator_revision() {
  EMU_REV=""
  sdk_root
  local f="$SDK/emulator/package.xml" l inrev="" maj="" min="" mic=""
  [[ -n "$SDK" && -f "$f" ]] || return 0
  while IFS= read -r l || [[ -n "$l" ]]; do
    [[ "$l" == *"<localPackage"* ]] && inrev=pkg
    [[ "$inrev" == pkg && "$l" == *"<revision>"* ]] && inrev=rev
    if [[ "$inrev" == rev ]]; then
      [[ "$l" =~ \<major\>([0-9]+)\< ]] && maj="${BASH_REMATCH[1]}"
      [[ "$l" =~ \<minor\>([0-9]+)\< ]] && min="${BASH_REMATCH[1]}"
      [[ "$l" =~ \<micro\>([0-9]+)\< ]] && mic="${BASH_REMATCH[1]}"
      [[ "$l" == *"</revision>"* ]] && break
    fi
  done < "$f"
  [[ -n "$maj" ]] && EMU_REV="$maj.${min:-0}.${mic:-0}"
  return 0
}
# 0 when version $1 >= $2 (X.Y.Z).
version_at_least() {
  local IFS=. a b i
  read -r -a a <<< "$1"; read -r -a b <<< "$2"
  for i in 0 1 2; do
    (( 10#${a[$i]:-0} > 10#${b[$i]:-0} )) && return 0
    (( 10#${a[$i]:-0} < 10#${b[$i]:-0} )) && return 1
  done
  return 0
}
emulator_problem() {
  EMU_PROBLEM=""
  emulator_revision
  if [[ -z "$SDK" ]]; then EMU_PROBLEM="no Android SDK found (ANDROID_HOME): Android Studio needs its emulator package to start any AVD"
  elif [[ -z "$EMU_REV" ]]; then EMU_PROBLEM="the SDK at $SDK has no emulator package: Android Studio needs it (SDK Manager > Android Emulator) to start any AVD"
  elif ! version_at_least "$EMU_REV" "$MIN_EMULATOR"; then EMU_PROBLEM="the SDK's emulator package is $EMU_REV: Android Studio needs $MIN_EMULATOR or later to start this AVD (update it in the SDK Manager)"
  fi
  return 0
}

# The launcher a shim should name: the path it was run as (Homebrew's bin/apksim survives upgrades, the versioned
# folder it leads to does not), as `beam install` does.
stable_launcher() {
  LAUNCHER="${APKSIM_LAUNCHER_PATH:-$SELF}"
  [[ "$LAUNCHER" == /* ]] || LAUNCHER="$PWD/${LAUNCHER#./}"
}

# Display size for config.ini (optional lines; Studio shows them): the presets' pixels and dpi (Device.java), or an
# explicit size. LCD="" when unknown.
lcd_for() {
  LCD=""
  local d="$1"
  case "$d" in
    phone) LCD="822 1782 320" ;;
    foldable) LCD="1682 1402 320" ;;
    tablet) LCD="2560 1600 320" ;;
    desktop) LCD="2880 1800 320" ;;
    tv) LCD="1920 1080 320" ;;
    galaxy-s25|galaxy-s25-plus|galaxy-s25-ultra) LCD="1080 2340 450" ;;
    galaxy-a56) LCD="1080 2340 420" ;;
    *)
      if [[ "$d" =~ ^([0-9]+)x([0-9]+)px@([0-9]+)dpi$ ]]; then LCD="$((10#${BASH_REMATCH[1]})) $((10#${BASH_REMATCH[2]})) $((10#${BASH_REMATCH[3]}))"
      elif [[ "$d" =~ ^([0-9]+)x([0-9]+)$ ]]; then LCD="$((10#${BASH_REMATCH[1]} * 2)) $((10#${BASH_REMATCH[2]} * 2)) 320"
      fi ;;
  esac
  return 0
}

write_kept() {  # DIR ID
  printf '%s\n' "$2" "Android Studio's Wipe Data deletes this file: the next Start then erases the app's data." > "$1/$KEPT.tmp" &&
    mv -f "$1/$KEPT.tmp" "$1/$KEPT"
}

release_version() {
  VERSION="source"
  [[ -f "$ROOT/work/release" ]] && { read -r VERSION < "$ROOT/work/release"; } 2>/dev/null || true
  return 0
}

install() {
  local name="" device="phone" config="" apk=""
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --name) [[ $# -gt 1 ]] || die "--name takes a name"; name="$2"; shift 2 ;;
      --device) [[ $# -gt 1 ]] || die "--device takes a device"; device="$2"; shift 2 ;;
      --config) [[ $# -gt 1 ]] || die "--config takes a saved configuration's name"; config="$2"; shift 2 ;;
      -h|--help) usage; exit 0 ;;
      -*) die "install: unknown option $1" ;;
      *) [[ -z "$apk" ]] || die "install takes one APK: an AVD is one app (install another AVD, with --name, for another)"; apk="$1"; shift ;;
    esac
  done
  [[ -n "$apk" ]] || die "install takes the app to run: apksim avd install [--name N] [--device D] [--config C] APP.apk"
  [[ -e "$apk" ]] || die "no such file: $apk"
  [[ "$apk" == /* ]] || apk="$PWD/${apk#./}"
  # The physical path: the launch is started by Studio, from another folder.
  if [[ -d "$apk" ]]; then apk="$(cd -P "$apk" && pwd)"; else apk="$(cd -P "${apk%/*}" && pwd)/${apk##*/}"; fi
  device_ok "$device" || die "--device: $device is no device:$DEVICES, WxH[@density] in dp or WxHpx@Ndpi (at least 160x160 dp, density 0.75-4)"
  [[ -z "$config" || "$config" =~ $NAME_RE ]] || die "--config takes a saved configuration's name (apksim config list)"
  [[ -n "$name" ]] || name="apksim_${device//[^a-zA-Z0-9._-]/_}"
  [[ "$name" =~ $NAME_RE ]] || die "an AVD name is letters, digits, '.', '_' and '-', and starts with none of '.' and '-': $name"

  mkdir -p "$AVD_HOME"
  local home; home="$(cd -P "$AVD_HOME" && pwd)"
  # Studio compares the console's `avd path` with this path= exactly, so it is written once, physical, no trailing slash.
  local dir="$home/$name.avd"
  read_ini_path "$name"
  if [[ -f "$AVD_HOME/$name.ini" ]]; then
    read_conf "$AVD_PATH"
    [[ -n "$C_MARK" ]] || die "an AVD named $name exists and is not apksim's: choose another --name"
    [[ "${AVD_PATH%/}" == "$dir" ]] || dir="${AVD_PATH%/}"
  elif [[ -e "$dir" ]]; then
    read_conf "$dir"
    [[ -n "$C_MARK" ]] || die "$dir exists and is not an apksim AVD: choose another --name"
  fi
  other_registration "$name" "$dir"
  [[ -z "$OTHER_INI" ]] || die "$dir is the folder of the AVD $OTHER_INI too: choose another --name"
  stable_launcher
  release_version
  local rel=""
  [[ "$home" == "$(cd -P "$USER_HOME" 2>/dev/null && pwd)/avd" ]] && rel="avd/$name.avd"

  case "$apk" in
    "$HOME/Documents/"*|"$HOME/Desktop/"*|"$HOME/.config/"*)
      warn "$apk is in a folder apksim's sandbox does not read (~/Documents, ~/Desktop, ~/.config): the AVD will not start; move it elsewhere" ;;
  esac

  # NAME.ini last, each file through a .tmp (and `|| die`: bash 3.2's set -e misses a failed redirection): an interrupted install leaves no AVD that Studio lists and apksim disowns.
  local new=""
  [[ -f "$dir/$SUB/apksim-avd.conf" ]] || new=1
  mkdir -p "$dir/$SUB/apksim-image"
  {
    echo "apksim.avd=1"
    echo "apk=$apk"
    echo "device=$device"
    [[ -n "$config" ]] && echo "config=$config"
    echo "launcher=$LAUNCHER"
    echo "version=$VERSION"
  } > "$dir/$SUB/apksim-avd.conf.tmp" || die "cannot write in $dir"
  mv -f "$dir/$SUB/apksim-avd.conf.tmp" "$dir/$SUB/apksim-avd.conf"
  local q="'$LAUNCHER'"
  [[ "$LAUNCHER" == *"'"* ]] && printf -v q '%q' "$LAUNCHER"
  cat > "$dir/$SUB/apksim-emulator.tmp" <<EOF || die "cannot write in $dir"
#!/bin/bash
# Written by \`apksim avd install\`: Android Studio runs this in place of the emulator for this AVD.
L=$q
[[ -x "\$L" ]] || { echo "FATAL | apksim is not at \$L: run apksim avd install again"; exit 1; }
exec "\$L" emulator "\$@"
EOF
  chmod 755 "$dir/$SUB/apksim-emulator.tmp"; mv -f "$dir/$SUB/apksim-emulator.tmp" "$dir/$SUB/apksim-emulator"
  cat > "$dir/$SUB/apksim-image/README" <<EOF || die "cannot write in $dir"
apksim runs this AVD (apksim avd install): there is no system image. Android Studio needs this folder to exist.
EOF
  # A new AVD starts with the app's data as it is; a repair leaves a pending Wipe Data (no $KEPT) pending.
  [[ -z "$new" ]] || write_kept "$dir" kept || die "cannot write in $dir"
  lcd_for "$device"
  {
    echo "# Written by apksim avd install. Android Studio starts apksim for this AVD (user-settings.ini)."
    echo "avd.ini.encoding=UTF-8"
    echo "AvdId=$name"
    echo "avd.ini.displayname=apksim $device"
    echo "image.sysdir.1=$dir/$SUB/apksim-image/"
    echo "abi.type=arm64-v8a"
    echo "hw.cpu.arch=arm64"
    if [[ -n "$LCD" ]]; then
      set -- $LCD
      echo "hw.lcd.width=$1"; echo "hw.lcd.height=$2"; echo "hw.lcd.density=$3"
    fi
    echo "tag.id=default"
    echo "target=android-37"
    echo "PlayStore.enabled=false"
  } > "$dir/config.ini.tmp" || die "cannot write in $dir"
  mv -f "$dir/config.ini.tmp" "$dir/config.ini"
  echo "emulatorBinary=$dir/$SUB/apksim-emulator" > "$dir/user-settings.ini.tmp" || die "cannot write in $dir"
  mv -f "$dir/user-settings.ini.tmp" "$dir/user-settings.ini"
  {
    echo "avd.ini.encoding=UTF-8"
    echo "path=$dir"
    [[ -n "$rel" ]] && echo "path.rel=$rel"
    echo "target=android-37"
  } > "$AVD_HOME/$name.ini.tmp" || die "cannot write in $AVD_HOME"
  mv -f "$AVD_HOME/$name.ini.tmp" "$AVD_HOME/$name.ini"

  echo "installed the AVD $name in $AVD_HOME: Android Studio's Device Manager starts and stops apksim with $apk"
  emulator_problem
  [[ -n "$EMU_PROBLEM" ]] && warn "$EMU_PROBLEM"
  cat <<EOF
- If the Device Manager does not list it, refresh it (or restart Android Studio).
- Start opens apksim's own window, not Studio's Running Devices. Stop ends the instance.
- Studio's Run puts a new build in the running device. The next Start opens this APK again: run apksim avd install with the new one to change it.
- Wipe Data erases the app's data at the next Start (as apksim --fresh). Cold Boot and snapshots do nothing here.
- apksim avd uninstall $name removes it.
EOF
}

uninstall() {
  [[ $# -eq 1 ]] || die "usage: apksim avd uninstall NAME"
  local name="$1"
  [[ "$name" =~ $NAME_RE ]] || die "no AVD named $name"
  read_ini_path "$name"
  local dir="${AVD_PATH%/}"
  if [[ -z "$dir" ]]; then
    # A folder with no NAME.ini (an interrupted install) is NAME's; one whose NAME.ini names no folder may not be.
    [[ ! -e "$AVD_HOME/$name.ini" ]] || die "$name is not an apksim AVD ($name.ini has no path=): remove it in Android Studio's Device Manager"
    [[ -d "$AVD_HOME/$name.avd" ]] || die "no AVD named $name in $AVD_HOME"
    dir="$AVD_HOME/$name.avd"
  fi
  read_conf "$dir"
  [[ -n "$C_MARK" ]] || die "$name is not an apksim AVD: remove it in Android Studio's Device Manager"
  # Only ever a folder named like an AVD's, whatever NAME.ini's path= says.
  [[ "$dir" == /*.avd && "${dir##*/}" != .avd ]] || die "$name's folder $dir is not an AVD folder: remove it by hand"
  other_registration "$name" "$dir"
  [[ -z "$OTHER_INI" ]] || die "$dir is the folder of the AVD $OTHER_INI too: remove $AVD_HOME/$name.ini or $OTHER_INI.ini by hand"
  lock_avd "$dir" || die "cannot lock $dir (is $name starting?)"  # until this process ends
  running_pid "$dir" "$name"
  [[ -z "$RUNNING_PID" ]] || die "$name is running (pid $RUNNING_PID): stop it first (Stop in the Device Manager, or adb emu kill)"
  rm -f "$AVD_HOME/$name.ini"
  rm -rf "$dir"
  echo "removed the AVD $name"
}

list() {
  local f name any=""
  for f in "$AVD_HOME"/*.ini; do
    [[ -f "$f" ]] || continue
    name="${f##*/}"; name="${name%.ini}"
    read_ini_path "$name"
    read_conf "${AVD_PATH%/}"
    [[ -n "$C_MARK" ]] || continue
    any=1
    running_pid "${AVD_PATH%/}" "$name"
    check "$name"
    local state="stopped"
    [[ -n "$RUNNING_PID" ]] && state="running (pid $RUNNING_PID)"
    [[ ${#PROBLEMS[@]} -gt 0 ]] && state="$state, broken (apksim avd status $name)"
    printf '%s\t%s\t%s\t%s\n' "$name" "$C_DEVICE" "$C_APK" "$state"
  done
  [[ -n "$any" ]] || echo "no apksim AVDs in $AVD_HOME (apksim avd install APP.apk)"
}

# PROBLEMS: what stops NAME from starting from Studio.
check() {
  PROBLEMS=()
  local name="$1" dir
  read_ini_path "$name"
  dir="${AVD_PATH%/}"
  read_conf "$dir"
  if [[ -z "$C_MARK" ]]; then PROBLEMS+=("not an apksim AVD (no $dir/$SUB/apksim-avd.conf)"); return 0; fi
  local bin=""
  if [[ -f "$dir/user-settings.ini" ]]; then
    while IFS= read -r l || [[ -n "$l" ]]; do [[ "$l" == emulatorBinary=* ]] && bin="${l#emulatorBinary=}"; done < "$dir/user-settings.ini"
  fi
  [[ "$bin" == "$dir/$SUB/apksim-emulator" ]] || PROBLEMS+=("user-settings.ini does not name the shim (emulatorBinary): Studio would start Google's emulator")
  [[ -x "$dir/$SUB/apksim-emulator" ]] || PROBLEMS+=("the shim $dir/$SUB/apksim-emulator is missing")
  [[ -d "$dir/$SUB/apksim-image" ]] || PROBLEMS+=("$dir/$SUB/apksim-image is missing: Studio calls the AVD broken")
  [[ -n "$C_LAUNCHER" && -x "$C_LAUNCHER" ]] || PROBLEMS+=("the launcher it names is gone: $C_LAUNCHER")
  [[ -e "$C_APK" ]] || PROBLEMS+=("the APK is gone: $C_APK")
  emulator_problem
  [[ -z "$EMU_PROBLEM" ]] || PROBLEMS+=("$EMU_PROBLEM")
  return 0
}

status() {
  local names=() f n bad=0
  if [[ $# -gt 0 ]]; then names=("$@")
  else
    for f in "$AVD_HOME"/*.ini; do
      [[ -f "$f" ]] || continue
      n="${f##*/}"; n="${n%.ini}"; read_ini_path "$n"; read_conf "${AVD_PATH%/}"
      [[ -n "$C_MARK" ]] && names+=("$n")
    done
  fi
  [[ ${#names[@]} -gt 0 ]] || { echo "no apksim AVDs in $AVD_HOME"; return 0; }
  for n in "${names[@]}"; do
    [[ "$n" =~ $NAME_RE && -f "$AVD_HOME/$n.ini" ]] || { echo "$n: no such AVD in $AVD_HOME"; bad=1; continue; }
    check "$n"
    running_pid "${AVD_PATH%/}" "$n"
    if [[ ${#PROBLEMS[@]} -eq 0 ]]; then
      echo "$n: ok${RUNNING_PID:+, running (pid $RUNNING_PID)} ($C_APK, $C_DEVICE)"
    else
      bad=1
      echo "$n: broken (apksim avd install --name $n ... repairs it):"
      for f in "${PROBLEMS[@]}"; do echo "  - $f"; done
    fi
  done
  return $bad
}

# What Android Studio's Start runs (through the shim), with the emulator's arguments. It is a launch: few forks.
# Errors go to stdout as `FATAL | ...`, which Studio shows in a balloon.
emulator() {
  local name="" headless="" fresh="" wipe="" a
  fatal() { echo "FATAL | $*"; exit 1; }
  while [[ $# -gt 0 ]]; do
    a="$1"; shift
    case "$a" in
      -avd) [[ $# -gt 0 ]] || fatal "-avd takes a name"; name="$1"; shift ;;
      @*) name="${a#@}" ;;
      -netdelay|-netspeed|-snapshot|-idle-grpc-timeout|-studio-params|-port|-gpu|-feature) [[ $# -gt 0 ]] && shift ;;
      -qt-hide-window|-grpc-use-token|-no-snapstorage|-no-snapshot*|-no-boot-anim) ;;
      -no-window) headless=1 ;;
      -wipe-data) fresh=1 ;;
      -version) release_version; echo "apksim $VERSION: an Android Studio AVD shim (apksim avd), not the Android Emulator"; exit 0 ;;
      -accel-check) echo "accel:"; echo "0"; echo "apksim needs no hypervisor"; echo "accel"; exit 0 ;;
      -list-avds)
        local f n
        for f in "$AVD_HOME"/*.ini; do
          [[ -f "$f" ]] || continue
          n="${f##*/}"; n="${n%.ini}"; read_ini_path "$n"; read_conf "${AVD_PATH%/}"
          [[ -n "$C_MARK" ]] && echo "$n"
        done
        exit 0 ;;
      -*) echo "WARNING | apksim ignores $a" ;;
      *) ;;  # the value of an option it ignores
    esac
  done
  [[ -n "$name" ]] || fatal "no AVD named: apksim emulator -avd NAME"
  [[ "$name" =~ $NAME_RE ]] || fatal "no AVD named $name"
  read_ini_path "$name"
  [[ -n "$AVD_PATH" ]] || fatal "no AVD named $name in $AVD_HOME"
  local path="$AVD_PATH"
  read_conf "${path%/}"
  [[ -n "$C_MARK" ]] || fatal "$name is not an apksim AVD (no $SUB/apksim-avd.conf in $path)"
  [[ -e "$C_APK" ]] || fatal "the APK of $name is gone: $C_APK (apksim avd install --name $name APP.apk)"
  # The pid Studio reads to tell the AVD runs, and to stop it when its console does not answer: this process's, which
  # the launcher, then the JVM or the warm launch's client, keep (each execs). The sandboxed JVM cannot write here.
  # One instance per AVD: the look and the write are one step for two starts at once.
  local dir="${path%/}"
  lock_avd "$dir" || fatal "cannot lock $name (cannot write in $dir, it was just removed, or another start of it hangs)"
  running_pid "$dir" "$name"
  [[ -z "$RUNNING_PID" ]] || fatal "$name is already running (pid $RUNNING_PID)"
  printf '%s' "$$" > "$dir/hardware-qemu.ini.lock" || fatal "cannot write $dir/hardware-qemu.ini.lock"
  unlock_avd  # before the launch, whose processes would keep it
  # Gone: Studio's Wipe Data deleted it. A new id, for which the runtime erases the app's data, as the emulator's first
  # boot after a wipe does; it keeps the id once that is done, so a start that fails before leaves the wipe to the next.
  if [[ -f "$dir/$KEPT" ]]; then { read -r wipe < "$dir/$KEPT"; } 2>/dev/null || true
  else wipe="$$-$RANDOM$RANDOM$RANDOM"; write_kept "$dir" "$wipe" || fatal "cannot write $dir/$KEPT"
  fi
  local args=(--avd "$name" --avd-path "$path" --device "${C_DEVICE:-phone}")
  [[ -n "$C_CONFIG" ]] && args+=(--config "$C_CONFIG")
  [[ -n "$headless" ]] && args+=(--headless)
  [[ -n "$fresh" ]] && args+=(--fresh)
  [[ "$wipe" =~ ^[0-9]+-[0-9]+$ ]] && args+=(--avd-wipe "$wipe")
  exec "$SELF" "${args[@]}" "$C_APK"
}

usage() {
  cat <<'EOF'
apksim avd install [--name NAME] [--device DEVICE] [--config SAVED] APP.apk
    an AVD that Android Studio's Device Manager lists: Start runs apksim with APP.apk, Stop ends it
    (default name apksim_DEVICE; again with the same name updates or repairs it)
apksim avd uninstall NAME        remove it (not while it runs)
apksim avd list                  the apksim AVDs, their apps and whether they run
apksim avd status [NAME]         what would stop one from starting (exit 1 when something does)
EOF
}

case "$CMD" in
  install) install "$@" ;;
  uninstall|remove) uninstall "$@" ;;
  list) list ;;
  status) status "$@" ;;
  emulator) emulator "$@" ;;
  ""|-h|--help|help) usage ;;
  *) usage >&2; exit 2 ;;
esac
