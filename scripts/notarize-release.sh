#!/bin/bash
# Sign a tag's dist in a disposable GitHub-hosted runner, or with --local on the
# owner's Mac with the identity and notary profile of its login keychain
# (scripts/release-local.sh). --verify tests the result without secrets.
# --tickets checks a published download without its APK.
set -euo pipefail
version=${1:?version}
dist=${2:?dist directory}
mode=${3:---sign}
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+([-+][0-9A-Za-z.-]+)?$ ]] || { echo "invalid release version" >&2; exit 1; }
case "$mode" in
  --sign)
    [[ "${RUNNER_ENVIRONMENT:-}" == github-hosted && "${GITHUB_REF:-}" == "refs/tags/v$version" ]] || exit 1
    : "${MAC_CERTIFICATE:?missing signing certificate}" "${MAC_CERTIFICATE_PASSWORD:?missing certificate password}"
    : "${MAC_APPLE_ID:?missing Apple ID}" "${MAC_APP_PASSWORD:?missing app-specific password}"
    ;;
  --local)
    # Never in a workflow: a self-hosted runner's jobs must not reach the login keychain.
    [[ -z "${GITHUB_ACTIONS:-}" ]] || { echo "--local is for a terminal, not a workflow" >&2; exit 1; }
    ;;
  --verify|--tickets) ;;
  *) exit 1 ;;
esac
script="$(cd "$(dirname "$0")" && pwd)/sign-macos.py"
cd "$dist"
name="apksim-$version-macos-arm64"
apk="apksim-testapp-$version.apk"
archive="$name.tar.gz"
tmp=$(mktemp -d)
keychain=
restore_search_list=
cleanup() {
  if [[ -n "$restore_search_list" ]]; then
    security list-keychains -d user -s ${original[@]+"${original[@]}"} || echo "Could not restore keychain search list" >&2
  fi
  if [[ -n "${keychain:-}" ]]; then
    security delete-keychain "$keychain" || true
  fi
  chmod -R u+w "$tmp"
  rm -rf "$tmp"
}
trap cleanup EXIT

# Match exact filenames, including for prerelease versions.
check_sum() {
  local sum
  sum=$(awk -v name="$1" '$2 == name || $2 == "*" name {print $1}' SHA256SUMS)
  [[ "$sum" =~ ^[0-9a-f]{64}$ ]] || { echo "missing or ambiguous checksum for $1" >&2; exit 1; }
  printf '%s  %s\n' "$sum" "$1" | shasum -a 256 -c -
}
check_sum "$archive"
if [[ "$mode" != --tickets ]]; then check_sum "$apk"; fi
tar -xzpf "$archive" -C "$tmp"
tree="$tmp/$name"
[[ "$(cat "$tree/work/release")" == "$version" ]]
# The owner's name of each entry is the hosted runner's, whoever signs: a tarball says who packed it.
repack() {
  COPYFILE_DISABLE=1 tar -C "$tmp" --uname runner --gname staff -czf "$archive.tmp" "$name"
  mv "$archive.tmp" "$archive"
  shasum -a 256 "$archive" "$apk" > SHA256SUMS
}
# The one Developer ID Application identity's hash, in the keychain given or the search list.
find_identity() {
  local found
  found=$(security find-identity -v -p codesigning "$@" | awk '/"Developer ID Application:/{print $2}' | sort -u)
  [[ "$found" =~ ^[A-Fa-f0-9]{40}$ ]] || { echo "expected one Developer ID Application identity" >&2; return 1; }
  printf '%s\n' "$found"
}
if [[ "$mode" == --local ]]; then
  identity=$(find_identity)
  python3 -I "$script" "$tree" --identity "$identity" --profile "${APKSIM_NOTARY_PROFILE:-apksim-notary}"
  repack
  exit 0
fi
if [[ "$mode" != --sign ]]; then
  python3 -I "$script" "$tree" --already-signed --check-notarization
  if [[ "$mode" == --verify ]]; then
    chmod -R u+w "$tree"
    xattr -rw com.apple.quarantine "0081;$(printf %x "$(date +%s)");Homebrew;$(uuidgen)" "$tree"
    chmod -R a-w "$tree"
    ln -s "$tree/apksim" "$tmp/apksim"
    APKSIM_HOME="$tmp/state" APKSIM_STANDBY=0 APKSIM_NOCACHE=1 "$tmp/apksim" \
      --headless --no-network --exit-after-first-frame "$PWD/$apk" 2>&1 | tee "$tmp/launch.log"
    grep -q first-frame "$tmp/launch.log"
    # The test app needs no library of the user's, which Flutter apps do (ANGLE).
    python3 -I "$script" "$tree" --check-java signed
  fi
  exit 0
fi

# Only the signing step has secrets. Use the same temporary keychain for
# codesign and notarytool, leaving the runner's login keychain alone.
export -n MAC_CERTIFICATE MAC_CERTIFICATE_PASSWORD MAC_APPLE_ID MAC_APP_PASSWORD
keychain="$tmp/signing.keychain-db"
# codesign --keychain selects the identity, but it still needs the search
# list to resolve the certificate chain. Save it before create-keychain.
security list-keychains -d user > "$tmp/keychains"
original=()
while IFS= read -r line; do
  [[ "$line" =~ ^[[:space:]]*\"(.*)\"[[:space:]]*$ ]] || exit 1
  original+=("${BASH_REMATCH[1]}")
done < "$tmp/keychains"
password=$(openssl rand -hex 32)
security create-keychain -p "$password" "$keychain"
security set-keychain-settings -lut 7200 "$keychain"
security unlock-keychain -p "$password" "$keychain"
printf %s "$MAC_CERTIFICATE" | /usr/bin/base64 -D > "$tmp/identity.p12"
security import "$tmp/identity.p12" -k "$keychain" -P "$MAC_CERTIFICATE_PASSWORD" -T /usr/bin/codesign
rm "$tmp/identity.p12"
security set-key-partition-list -S apple-tool:,apple:,codesign: -s -k "$password" "$keychain" >/dev/null
restore_search_list=1
security list-keychains -d user -s "$keychain" ${original[@]+"${original[@]}"}
identity=$(find_identity "$keychain")
team=$(security find-identity -v -p codesigning "$keychain" | sed -nE 's/.*Developer ID Application: .*\(([A-Z0-9]{10})\)".*/\1/p')
[[ "$team" =~ ^[A-Z0-9]{10}$ ]]
xcrun notarytool store-credentials release --keychain "$keychain" --apple-id "$MAC_APPLE_ID" \
  --team-id "$team" --password "$MAC_APP_PASSWORD" --validate
python3 -I "$script" "$tree" --identity "$identity" --profile release --keychain "$keychain"
repack
