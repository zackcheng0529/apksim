# apksim: agent guide

Runs unmodified Android APKs on an Apple Silicon Mac as one ordinary process, no VM. README.md has the results and
limits; [CONTRIBUTING.md](CONTRIBUTING.md) is the path for outside contributors. For an app adopting apksim in CI, start
with [the app-side skill](docs/skills/apksim-ci/SKILL.md) and [workflow templates](docs/ci-quickstart.md).

This file is loaded into every session, so it holds only what every session needs and the code does not show. How each
subsystem works, why, and what was measured is in `docs/internals/*.md` (index below), which nothing loads by itself:
read an area's file before changing or debugging it. The short rules that apply only to some folders are in
`.claude/rules/`: Claude Code loads each one with the files it is about; other agents, read `runtime.md` before editing
`runtime/`, `native.md` before `native/`, and `checks.md` before the launcher (`apksim`), `scripts/`,
`.github/`, `docker/`, `docs/` or `website/`.

## Owner's goals (in order asked)
1. Launch as fast as possible: done, and CI's `startup-gate` holds it (docs/startup-gate.md).
2. Run real APKs, including the owner's own app: done.
3. 120 fps. The average is there; some frames still take 9-12 ms instead of 8.3 (docs/internals/open-work.md).
4. The owner's app's device tests as a CI testbed: all pass (docs/ci-testbed.md; docs/plan.md phase 0 for what is left).

## How to work here
- Do what was asked. List other work worth doing at the end and leave it alone.
- Run the checks for what you changed, once, and the wider suite once at the end. Benchmark when the change touches the
  launch path, the frame loop or memory, or when asked. A bug that is hard to reproduce, a translator change or a
  native loader change deserves as much checking as it needs.
- Think for yourself about what other agents and reviewers report: check a finding against the code before acting on it.
- When a test passes on the emulator and fails here, find the mechanism with a trace before changing behaviour: two
  guesses broke hundreds of tests, and every fix in docs/ci-testbed.md came from a trace. `scripts/jdi/Trace.java` and
  `Ret.java`: translator-and-caches.md "Rules".

## Commands (from the checkout's root)
```bash
scripts/build.sh && scripts/train.sh          # after Java changes; without train.sh there is no AOT cache and launches are slow
scripts/build-native.sh                        # after any native/ change (no retrain needed)
./apksim --headless --control 7400 testapks/composeapp/app/build/outputs/apk/debug/app-debug.apk
python3 scripts/drive.py 7400 'wait 3000' 'tap 720 1690' 'wait 3000' 'frames' 'fps' 'quit'
scripts/relaunch.sh PORT APK [LOG] [OPTS...]   # restart yours (OPTS such as --headless go to apksim): a launch while the old one holds the port leaves the old build running
python3 scripts/bench.py 5 <apk> [<apk>...]   # launch times, cold and warm (--cold / --warm for one, --load 2x: busy Mac)
./apksim --instrument TEST.apk [-e class a.B#m] APP.apk    # androidTest run; scripts/instrument.py for suites
python3 scripts/run-quick-checks.py -j 4       # CI's quick checks
(cd testapks/composeapp && ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest)
```
- Launch with `--headless` for checks, because windows open over the owner's screen while they work. When the window
  itself is what is tested, `--window background`.
- Every control command, with arguments: docs/internals/control-commands.md. The ones to start with: `tap`, `tap-text`,
  `swipe`, `type`, `back`, `shot FILE.png`, `nodes`, `ui tree`, `activity`, `settle`, `logcat on`, `stats`, `restart`,
  `quit`. Send them with `drive.py PORT CMD...`, `ctl.py [@PID|@PORT] CMD` or `adb shell apksim CMD`; each answers one line.
- Coordinates are device pixels (phone: 822x1782, density 2). The test app's bottom bar is at y=1690: Home 130, Trips
  300, Settings 515, Shader 720. The FAB is at 733,1533.
- The owner's own app, its paths, coordinates and sign-in are in `~/.config/apksim/NOTES.md` (private, not in the repo):
  read it before working with that app.

## Reference notes (`docs/internals/`)
Other docs and code comments cite sections as `AGENTS.md "Name"`: those mean these files. To find a class, option,
command or issue number, `grep -rn NAME docs/internals docs`.
- `launch.md`: the launcher and its JVM flags, `Main`, the AOT cache, "Warm launches" (standbys), launch and memory
  benchmarks.
- `host.md`: `Host`'s frame loop, vsync and clock, input, the activity stack, crashes and exits, `settle`.
- `control-commands.md`: every `--control` command and the class behind it, and the JVM client in `client/`.
- `mac-window.md`: "Simulator features": the window, menus, launch options, device identity, the `apksim://` screens.
- `instrumentation-tests.md`: "Instrumentation tests": `--instrument`, `scripts/instrument.py`, the device behaviours a
  test run needs, the UiAutomator engine.
- `translator-and-caches.md`: the DEX to JVM translator, `ClassCache`, "The runtime's libraries", "Code loaded at run
  time", "Debugging app code".
- `robolectric-overrides.md`: apksim's copies of Robolectric classes, direct call sites, the gap tripwire (`Gaps`).
- `rendering.md`: `HwRenderer`, AGSL on Metal, `GpuBitmaps`, "GLES". `hwui-gpu-spike.md`: the HWUI-on-GPU go/no-go.
- `media.md`: "Video", audio, "Camera", "Per-instance costs", `Autofill`.
- `web-engine.md`: the browser engine behind `android.webkit.WebView` (optional: `work/runtime/web-engine`).
- `network.md`: "Network": the tap, record, replay, conditions, connectivity.
- `storage-and-device.md`: data slots, /sdcard, Settings, `DevicePaths`, `SysFiles`.
- `adb.md`: "adb device". `serve-and-beam.md`: "apksim serve", `apksim beam`, "MCP server".
- `recording.md`: the flight recorder, `apksim replay`, journeys, `--coverage`, `--record-profile`.
- `health-services.md`: Wear OS Health Services.
- `fold-and-skins.md`: folding devices, skins. `external-binders.md`: `ExternalBinders`.
- `external-service-trace-note.md`: the Google Play services pilots (`WearablePilot`, `FusedLocationPilot`).
- `native.md`: the ELF loader and the bionic shim.
- `scripts-docs-ci.md`: every script and what it checks, the documentation site, the CI jobs and legs.
- `test-app.md`: "The test app", "Test APKs", "Comparing with the emulator".
- `releases-and-linux.md`: "Releases", "Linux / Docker". `open-work.md`: "Open work", and ideas measured and not kept.

A new class, option, command, measurement or fix goes into the matching file there (and the user-facing `docs/` or
`website/` page), in its style: what it does, why, what was checked, what is not done. This file gets only a rule that a
session working on something else would break without knowing, in a line or two.

## Git and pull requests
The repo is public (https://github.com/aglose/apksim, Apache 2.0). `main` takes changes only through pull requests whose
required checks pass (`linux-smoke`, `startup-gate`, `release-checks`, and `outside-approval`: a pull request by
somebody who is not a collaborator needs a collaborator's approval). Do not approve one, or bypass the rule, unless the
owner asks.
- Work on a branch, push it, `gh pr create`, wait for the required checks, then make it one commit on `main`:
  `gh pr merge N --squash --author-email 7216340+aglose@users.noreply.github.com` (`--rebase` when a PR's commits are
  worth keeping apart).
- Keep branches current by rebasing on `origin/main` and `git push --force-with-lease` on your own branch, not by merging
  `main` in. A branch cut from another PR's branch is rebased once that PR lands: `git rebase --onto origin/main
  OLD_PARENT_TIP` (the parent's squash is a new commit, so a plain rebase would replay the parent's commits).
- CI does not cover the Mac-only parts (window, Metal, VideoToolbox, AOT timings): say in the PR what was checked locally.
- **Several sessions share this folder.** Commit only your own files, and do not switch branches, reset, stash, rebase
  or rewrite history here while another session may have uncommitted edits: a `git filter-repo` run here once threw
  away a peer's work in progress. Do git-side work in a worktree (`git worktree add DIR -b topic origin/main`), or
  ask the session working in the folder to commit first.
- **Nothing personal goes in the repo:** not in files, code comments, commit messages, PR titles or bodies,
  issues or release notes. That means no names of the owner's own apps, employer or servers, package names, hostnames,
  IP addresses, email addresses other than the GitHub noreply one, 1Password item names or sign-in values. Say "the
  owner's app" or describe it ("a large R8 app"). Private notes go in `~/.config/apksim/NOTES.md`.
  `scripts/hooks/check-private` enforces it: `pre-commit` checks the staged changes, `pre-push` the branch name and
  every commit the remote lacks (diff, message, author/committer email), against the terms in `~/.config/apksim/denylist` (private, one regex per
  line). CI runs the same check with the `PRIVATE_DENYLIST` repository secret. Commits use the GitHub noreply
  address (this checkout's local `git config user.email`), and so must squashed commits, whose author GitHub takes from
  the account, not the branch: hence `--author-email` above. Leave auto-merge off, and do not squash from a tool that
  takes no author email, because both use the account's own address (`--rebase` keeps the branch's own authors).
- **No AI attribution:** no `Co-Authored-By` trailer for Claude (or any other assistant) in commit messages, and no
  "Generated with" line in PR bodies; GitHub lists co-authors as contributors. `.claude/settings.json` turns Claude
  Code's own trailers off.
- **Every pull request gets a code review on Sonnet 5.6** before it is merged, however it was opened: run the
  `pr-reviewer` agent (`.claude/agents/pr-reviewer.md`, which names `claude-sonnet-5-6` by its exact id, as the
  `sonnet` alias can mean an older one), fix the findings that hold up on the branch and push, and report what it found
  and what was fixed or left. One round is enough unless a fix was large; a second looks only at what changed since. It
  is read-only and posts nothing to GitHub. Agents without the agent file: the same checklist, on Sonnet 5.6 where you
  can choose.
- **A fix for a user's report fixes the class, not the call that was reported:** the PR's "Siblings" section gives the
  command that lists the others of the same kind and says what became of each (fixed, or an issue number).
- `.claude/hooks/guard-command.py` refuses the slips above that cannot be taken back (a squash without an author email,
  discarding uncommitted work in the shared folder or a stash) and `pkill` on apksim's JVMs. If it stops you, do what its message
  says rather than rewording the command.

## Rules for every session
- Do not `pkill -f dev.apksim.Main`: the owner may have their own instance open (for example, logged in to their app),
  and standbys match it too. Quit your instances with `drive.py PORT quit`, standbys with `./apksim --stop-standbys`.
- Do not type or paste the owner's real passwords; they sign in themselves (Cmd+V in the window pastes the
  clipboard; 1Password fills in only Chrome).
  Do not read, print or edit `work/autofill/<package>.properties`, the owner's saved sign-in: what a tool prints stays in
  the transcript. If it is missing, ask the owner.
- `work/` is not source: jars, dylibs, fonts, `apksim.jar`, the AOT cache, app data. A new worktree needs its own: clone
  `work/lib`, `work/media` and `work/runtime` (`cp -Rc`, which costs no space) from a checkout as recent as `origin/main`
  (compare the `android-all` jar with what `scripts/setup.sh` expects; the main checkout can be many releases behind), and
  run `scripts/build-native.sh` when `native/` differs. A link breaks when the other worktree is removed, and building
  into a linked runtime changes everybody's. A worktree cut before a history rewrite shares no history with main (check
  `git log origin/main`): rebuild the change on main rather than pushing it.
- `scripts/build.sh` fails on compile errors and leaves the old jar in place: check its output before trusting a run.
- Measurements are noisy on a busy Mac: use interleaved A/B runs, not one-offs, and run each APK once first after a
  translator or class-cache change (launch.md "Rules").
- zsh is the shell: `==` and unquoted globs (`--include=*.kt`) break one-liners. Quote them, or use bash or python.
