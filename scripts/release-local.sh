#!/bin/bash
# Makes a release's Mac package, draft and Homebrew cask on the owner's Mac, so that no step waits for one of GitHub's
# (docs/internals/releases-and-linux.md "Signing on the owner's Mac"). The repository variable RELEASE_SIGNING=local
# makes release.yml leave these steps out.
#   scripts/release-local.sh draft VERSION [NOTES.md]   once the tag is pushed: waits for its promoted package, signs and
#                                                       notarizes it, checks it, makes the draft and tags the images
#   scripts/release-local.sh tap VERSION                once the draft is published: checks the public download and
#                                                       puts it in the Homebrew tap
# Run it from a checkout of the tag. It needs a Developer ID Application identity in the login keychain, the notary
# profile apksim-notary (`xcrun notarytool store-credentials apksim-notary`; APKSIM_NOTARY_PROFILE names another) and gh.
# A failed `draft` can be run again: a package signed for the same commit and run is kept, and a complete draft goes on to
# the image tags. Publish only once it has said that the draft is ready.
set -euo pipefail
usage() { sed -n '2,12s/^# \{0,1\}//p' "$0"; exit 2; }
[[ $# -ge 2 ]] || usage
command=$1 version=$2 notes=${3:-}
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+([-+][0-9A-Za-z.-]+)?$ ]] || { echo "release-local.sh: $version is not a version" >&2; exit 2; }
[[ -z "$notes" || -f "$notes" ]] || { echo "release-local.sh: no file $notes" >&2; exit 2; }
[[ "$(uname -s)" == Darwin && -z "${GITHUB_ACTIONS:-}" ]] || { echo "release-local.sh: run it in a terminal on a Mac" >&2; exit 1; }
[[ -z "$notes" ]] || notes="$(cd "$(dirname "$notes")" && pwd)/$(basename "$notes")"
cd "$(dirname "$0")/.."
repo=aglose/apksim
tag="v$version"
archive="apksim-$version-macos-arm64.tar.gz"
apk="apksim-testapp-$version.apk"
work="${APKSIM_RELEASE_DIR:-$HOME/.cache/apksim-release}/$version"
say() { echo "$(date +%T) $*"; }
die() { echo "release-local.sh: $*" >&2; exit 1; }

# "draft NAMES", "published NAMES" or nothing. By the list: a draft has no address by its tag.
release_state() {
  gh api --paginate "repos/$repo/releases?per_page=100" \
    --jq ".[] | select(.tag_name == \"$tag\") | (if .draft then \"draft\" else \"published\" end) + \" \" + ([.assets[] | select(.state == \"uploaded\") | .name] | sort | join(\" \"))"
}
wanted="$(printf '%s\n' "$archive" "$apk" SHA256SUMS | LC_ALL=C sort | paste -sd ' ' -)"

# Waits until job NAME of run RUN has succeeded; fails when the job or its run ended otherwise, or GitHub cannot be asked
# for five minutes.
wait_job() {
  local run=$1 job=$2 state misses=0
  while :; do
    if state=$(gh run view "$run" -R "$repo" --json status,jobs --jq ".status as \$s | [.jobs[] | select(.name == \"$job\")][0] | \"\(\$s) \(.conclusion // \"\")\""); then
      misses=0
    else
      state="" misses=$((misses + 1))
      [[ $misses -lt 30 ]] || die "could not read run $run"
    fi
    case "$state" in
      *" success") return 0 ;;
      *" failure"|*" cancelled"|*" skipped"|*" timed_out"|"completed "*) die "$job of run $run: $state" ;;
    esac
    sleep 10
  done
}

commit=
tag_commit() {
  # The tag as GitHub has it, and this checkout on it: the scripts and the cask that are used are the tag's.
  commit=$(git ls-remote "https://github.com/$repo" "refs/tags/$tag" "refs/tags/$tag^{}" | awk '{c=$1} END {print c}')
  [[ -n "$commit" ]] || die "GitHub has no tag $tag"
  [[ "$(git rev-parse HEAD)" == "$commit" ]] || die "this checkout is not at $tag (git worktree add --detach DIR $tag)"
}

draft() {
  tag_commit
  local run="" state signed
  # Or GitHub would sign and draft it too.
  [[ "$(gh variable get RELEASE_SIGNING -R "$repo")" == local ]] ||
    die "the repository variable RELEASE_SIGNING is not local, so GitHub signs this release (docs/internals/releases-and-linux.md)"
  state=$(release_state)
  case "$state" in
    published*) die "$tag is published already" ;;
    ""|"draft $wanted") ;;
    *) die "$tag has an incomplete draft ($state): delete it (gh release delete $tag) and run this again" ;;
  esac
  # This commit's run: a tag that was moved has an older one, and a new one is listed some seconds after the push.
  for _ in $(seq 24); do
    run=$(gh run list -R "$repo" --workflow release.yml --event push --branch "$tag" --commit "$commit" --limit 1 \
      --json databaseId --jq '.[0].databaseId // empty') || run=
    [[ -z "$run" ]] || break
    sleep 5
  done
  [[ -n "$run" ]] || die "no release.yml run for $tag at ${commit:0:9}"
  # By commit and run: a tag that was moved is another build of the same version.
  work="$work/${commit:0:9}-$run"
  mkdir -p "$work"
  signed="$work/signed"
  if [[ -z "$state" ]]; then
    say "waiting for run $run's promoted package"
    wait_job "$run" promote
    if [[ ! -f "$signed/SHA256SUMS" ]]; then
      rm -rf "$work/dist" "$signed"
      gh run download "$run" -R "$repo" -n promoted-dist -D "$work/dist" ||
        die "run $run has no promoted-dist: a package built from the tag is signed on GitHub (release.yml notarize)"
      say "signing and notarizing"
      scripts/notarize-release.sh "$version" "$work/dist" --local
      say "checking the signed package"
      scripts/notarize-release.sh "$version" "$work/dist" --verify
      mv "$work/dist" "$signed"
    else
      say "using the package signed before"
      scripts/notarize-release.sh "$version" "$signed" --verify
    fi
    say "making the draft"
    local args=(--generate-notes)
    [[ -z "$notes" ]] || args=(--notes-file "$notes")
    (cd "$signed" && gh release create "$tag" -R "$repo" --draft --verify-tag --title "apksim $version" "${args[@]}" \
      "$archive" "$apk" SHA256SUMS >/dev/null) || die "the draft failed: check for a partial one (gh release view $tag) and delete it"
    state=$(release_state)
    [[ "$state" == "draft $wanted" ]] || die "the draft is not complete: $state"
  fi
  # A draft of the tag's older commit is complete too.
  gh release download "$tag" -R "$repo" -p SHA256SUMS -O - > "$work/draft-sums" || die "could not read the draft's SHA256SUMS: run this again"
  cmp -s "$work/draft-sums" "$signed/SHA256SUMS" ||
    die "the draft does not hold the package signed here for ${commit:0:9}: delete it (gh release delete $tag) and run this again"
  say "tagging the images (do not publish the draft before they are)"
  local before images=""
  before=$(gh run list -R "$repo" --workflow release-images.yml --limit 1 --json databaseId --jq '.[0].databaseId // 0')
  gh workflow run release-images.yml -R "$repo" --ref "$tag" -f "version=$version" -f "run=$run"
  for _ in $(seq 30); do
    sleep 4
    images=$(gh run list -R "$repo" --workflow release-images.yml --branch "$tag" --limit 1 --json databaseId \
      --jq ".[] | select(.databaseId > $before) | .databaseId") || images=
    [[ -z "$images" ]] || break
  done
  [[ -n "$images" ]] || die "release-images.yml did not start: the images are not tagged, so do not publish; run this again"
  (wait_job "$images" tag) || die "the images are not tagged, so do not publish; run this again"
  say "the draft of $tag is ready, its images are tagged: https://github.com/$repo/releases"
}

tap() {
  tag_commit
  local state sha dir
  state=$(release_state)
  [[ "$state" == "published $wanted" ]] || die "$tag is not published with its three files (${state:-no release})"
  [[ "$(gh api "repos/$repo/releases/latest" --jq .tag_name)" == "$tag" ]] || die "$tag is not the latest release: the tap stays as it is"
  dir=$(mktemp -d)
  trap 'rm -rf "'"$dir"'"' EXIT
  gh release download "$tag" -R "$repo" -D "$dir/dist" -p SHA256SUMS -p "$archive"
  scripts/notarize-release.sh "$version" "$dir/dist" --tickets
  sha=$(shasum -a 256 "$dir/dist/$archive" | cut -d' ' -f1)
  [[ "$sha" =~ ^[0-9a-f]{64}$ ]] || die "no checksum for $archive"
  gh repo clone aglose/homebrew-apksim "$dir/tap" -- -q
  mkdir -p "$dir/tap/Casks"
  sed -e "s/@VERSION@/$version/g" -e "s/@SHA256@/$sha/" packaging/homebrew/apksim.rb > "$dir/tap/Casks/apksim.rb"
  # The noreply address: the account's own email never goes into public history.
  local who mail=7216340+aglose@users.noreply.github.com
  who=$(git config user.name)
  cd "$dir/tap"
  git add Casks/apksim.rb
  if git diff --cached --quiet; then say "the tap already has $version"; return; fi
  GIT_AUTHOR_NAME="$who" GIT_COMMITTER_NAME="$who" GIT_AUTHOR_EMAIL="$mail" GIT_COMMITTER_EMAIL="$mail" \
    git commit -q -m "apksim $version"
  git push -q origin HEAD
  say "the tap has $version"
}

case "$command" in
  draft) draft ;;
  tap) tap ;;
  *) usage ;;
esac
