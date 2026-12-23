#!/bin/bash
# What a pull request or push to main changed, as the job outputs of ci.yml and release.yml, so that only the checks it
# can affect run (a manual run, or a diff that cannot be read, runs all). A push to main is compared with the last commit of
# main whose run of the same workflow passed, not with the push before it: main checks the newest of the pushes that came
# during a run, and what failed or was left out is the next run's to check. The outputs:
# - code: anything but docs and text files (Markdown, .txt, docs/, licence and notice files, .claude/). Without it no
#   job runs but `linux-smoke`, which still holds the privacy check.
# - startup: anything a packaged Mac launch is built from or reads (not the test app, the Linux image, Linux-only
#   natives, CI's own check scripts or Python tools: the gate launches the anchor's test app). Else no Mac runner.
#   (scripts/relocate-libs.java is no tool: build.sh makes work/runtime/lib with it.)
# - arm64: on pull requests, what can differ on arm64 Linux (natives, Libc's flags, the image, the Gradle build, the Linux build
#   action, the native fixtures) and the scripts its jobs run; on main, every code change runs arm64.
# - loader: on pull requests, what the Mac's ELF loader and bionic shim are made of and tested with (native/, the
#   Java beside them, android.system.Os's calls, the fixture libraries and their tests), MediaCodec's encoders and the SAX parser; on main, every code change runs `mac-native`.
# - affected: on pull requests, what scripts/affected-check.py exercises: the selection scripts, instrument.py and what it
#   imports, the runtime's class and resource recorders (the probes the translator puts in, the resources the asset manager
#   reports), the test app's files and build it changes and reads, and every device test: it runs them all, and one with no
#   record, or that notices a file it breaks, makes it fail; on main, every code change runs it.
# - cpu: on pull requests, what most of a test run's CPU goes to (the DEX translator, class loading and its caches, the
#   framework jar, the Robolectric copies, the test runner, the image's recipe) and the gate itself: `test-cpu-gate`, which is
#   advisory, runs for those; on main, every code change runs it.
# - app: whether the test app's own sources changed (what `changed-lines` reports on).
# - image: on pull requests, which of the release images release.yml builds and checks. `true`: both, for how they are
#   built, loaded, checked and promoted (docker/Dockerfile, but not docker/scripts.list: a script more, like a change to one
#   that is there, reaches ci.yml's image, and is the same file on both architectures). `compat`: the arm64 one and the leg
#   that reads its report, for `apksim compat`, which looks at the APK's libraries for the machine it runs on. `false`:
#   other changes reach the same Dockerfile's image through ci.yml's legs.
# - package: on pull requests, what the Mac package is built from or ships (the launcher, setup, training, packaging, the
#   scripts).
#   scripts/ci-changes.sh EVENT REF BASE HEAD   (writes to $GITHUB_OUTPUT; BASE is a pull request's; GH_TOKEN with
#                                                actions: read for main's; GREEN_BASE=SHA in place of asking)
#   scripts/ci-changes.sh --files < LIST        (prints them for a pull request that changed the files on stdin)
set -euo pipefail
code=true startup=true arm64=true loader=true affected=true cpu=true app=true image=true package=true
files="" pr="" base=""
if [[ "$1" == --files ]]; then
  files="$(cat)" pr=1
else
  EVENT="$1" REF="$2" BASE="$3" HEAD_SHA="$4"
  if [[ "$EVENT" == pull_request ]]; then
    pr=1
    files="$(git diff --no-renames --name-only "$BASE...$HEAD_SHA")"
  elif [[ "$EVENT" == push && "$REF" == refs/heads/main ]]; then
    workflow="${GITHUB_WORKFLOW_REF:-ci.yml}"; workflow="${workflow%%@*}"  # OWNER/REPO/.github/workflows/FILE@REF
    runs="repos/${GITHUB_REPOSITORY:-}/actions/workflows/${workflow##*/}/runs?branch=main&event=push&status=success&per_page=1"
    base="${GREEN_BASE-$(gh api "$runs" --jq '.workflow_runs[0].head_sha // empty' || true)}"
    if [[ "$base" =~ ^[0-9a-f]{40}$ ]] && git merge-base --is-ancestor "$base" "$HEAD_SHA" 2>/dev/null; then
      files="$(git diff --no-renames --name-only "$base..$HEAD_SHA")"
    else
      echo "no passed run of main to compare with ('$base'): everything runs" >&2
      base=""
    fi
  fi
fi
docs='(\.md|\.txt)$|^docs/|^\.claude/|^website/|^scripts/docs-site\.py$|^\.github/workflows/docs\.yml$|^(LICENSE|NOTICE)(\.md|\.txt)?$'
linux_only='^(testapks/|docker/|native/linux/|packaging/|\.github/actions/|\.github/workflows/(ci|release|corpus|main-commits|retry-hosted-runner|throughput|visual-diff)\.yml$|scripts/hooks/|scripts/jdi/)|^scripts/[^/]+\.(py|java|json)$|^scripts/(ci-[a-z-]+|docker-build|check-[a-z0-9-]+|[a-z0-9-]+-check)\.sh$'
arm='^(native/|runtime/src/main/java/dev/apksim/Libc\.java$|docker/Dockerfile$|build\.gradle\.kts$|settings\.gradle|gradle/|\.github/actions/linux-build/|testapks/(loader|bitmap|media|fd)-fixture/|scripts/((docker-build|ci-(smoke|lanes|load-image|builder|class-apks))\.sh|ci-fetch-artifact\.py)$)'
loader_re='^(apksim$|native/[^/]+$|scripts/((build-native|prepare-runtime|setup|native-loader-check|native-overflow-check)\.sh|(instrument|canvas-check|ctl|native-census|native-stubs-check|so-imports)\.py)$|runtime/src/main/java/dev/apksim/(AppLoader|Descriptors|DexLoading|ElfLoader|Errnos|FastNativeLoader|FileAttributes|JniNames|Libc|LocalSockets|Native[A-Za-z]*|Os(Files|Memory)|RemoteFds|ReplacedClasses|ShadowSim(Parcel|Process|SharedMemory|StatFs)|SystemLoader|DevicePaths|Crashes|SimWindow|Restarts|Main|net/DeviceCa|gl/(Gl|ShadowSimEGL14))\.java$|runtime/src/main/java/dev/apksim/video/(SimAudio|SimEncoder|H264Encoder|ShadowSimMediaCodec|EglWindow|VideoSurfaces)\.java$|testapks/(loader|bitmap|fd)-fixture/|testapks/composeapp/plugin/src/main/jniLibs/|testapks/composeapp/app/src/main/(jniLibs/|assets/loader-fixture/|kotlin/.*/(Loader|OnLoad|Page|Bitmap|Fd|Egl|Inotify|Code|Fortify|Missing|Raw)Fixtures?\.kt$)|testapks/composeapp/app/src/androidTest/kotlin/.*/(Native[A-Za-z]*|DexLoading|DescriptorOwnership|FrameworkNatives|ProcFiles|CaFolder|Inotify|MediaCodecs|Os(Files|Memory|Descriptors)|XmlSax)Test\.kt$|\.github/workflows/ci\.yml$)'
affected_re='^(scripts/(affected[a-z-]*|instrument|accounting|capacity|coverage|subsystem-audit|suites|suitetimes|workers)\.py$|runtime/src/main/java/(dev/apksim/(Instrument|ResourceHits|ClassCache|dex/(Probes|Coverage|ClassTranslator))|org/robolectric/res/android/CppAssetManager2)\.java$|testapks/composeapp/(gradlew$|[^/]+\.(kts|properties)$|gradle/|app/[^/]+\.(kts|pro)$|app/src/main/kotlin/dev/apksim/composeapp/(NullBindingService|MainActivity)\.kt$|app/src/androidTest/)|\.github/workflows/ci\.yml$)'
cpu_re='^(docker/Dockerfile$|build\.gradle\.kts$|scripts/(test-cpu-gate[^/]*|train\.sh|instrument\.py)$|runtime/src/main/java/(org/robolectric/|dev/apksim/(dex/|(AppClasses|ApkCache|ClassCache|DexLoading|FrameworkFlattener|Instrument)\.java$)))'
image_re='^(\.github/workflows/release\.yml|docker/Dockerfile|scripts/(docker-build\.sh|ci-(builder|class-apks|load-image)\.sh|ci-fetch-artifact\.py|promote-release\.py|throughput\.py))$|^\.github/actions/linux-build/'
compat_re='^scripts/(compat-stubs\.tsv|(compat|compat-check|so-imports|subsystem-audit)\.py)$'
package_re='^(\.github/workflows/release\.yml|scripts/(package-release|shipped-scripts-check|notarize-release|release-local|setup|train|jdk|use)\.sh|apksim|install\.sh|scripts/(ctl|drive|instrument|throughput|affected|accounting|suites|suitetimes|workers|coverage|snapshot|crawl|crawl-select|pr-evidence|device-profile|replay-adb|mcp|sign-macos|sign-macos-check|promote-release)\.py)$|^packaging/'
if [[ -n "$files" ]]; then
  has() { grep -qE "$1" <<<"$files"; }
  grep -qvE "$docs" <<<"$files" || code=false
  mac="$(grep -vE "$docs" <<<"$files" | grep -vE "$linux_only" || true)"
  [[ -n "$mac" ]] || has '^scripts/((startup|footprint)-gate|relocate-libs\.java$)' || startup=false
  has '^testapks/composeapp/app/src/main/' || app=false
  if [[ -n "$pr" ]]; then
    has "$arm" || arm64=false
    has "$loader_re" || loader=false
    has "$affected_re" || affected=false
    has "$cpu_re" || cpu=false
    has "$package_re" || has "$compat_re" || package=false
    if ! has "$image_re"; then if has "$compat_re"; then image=compat; else image=false; fi; fi
  fi
fi
[[ -z "$base" ]] || echo "compared with $base, the last commit of main whose run passed" >&2
for o in code startup arm64 loader affected cpu app image package; do echo "$o=${!o}"; done | tee -a "${GITHUB_OUTPUT:-/dev/null}"
