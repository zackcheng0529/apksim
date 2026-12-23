---
name: release
description: Merge every open apksim pull request, refresh the docs (website/, docs/, docs/internals/, README.md) for what landed, then tag the next version and publish the release. Use when the owner says "release", "cut a release", "merge everything and publish", or "ship it".
---

# apksim release

One run does: merge open PRs, update docs, tag, publish. The owner asked for this so they do not have to prompt each
step; do not stop to ask between steps. Stop only at a **stop condition** below.

Rules from AGENTS.md apply throughout (read "Git and pull requests" if unsure):
- `main` changes only through PRs whose required checks pass. Merge with
  `gh pr merge N --squash --author-email 7216340+aglose@users.noreply.github.com` (`--rebase` for a PR whose commits
  should stay apart). No `--auto`, no `--merge` and no squash without `--author-email`: each takes the account's own
  email into public history. `.claude/hooks/guard-command.py` refuses them.
- Nothing personal in anything pushed: no names of the owner's apps, employer, servers, package names, hostnames,
  emails (except the noreply one). `scripts/hooks/check-private` enforces it.
- No AI attribution anywhere: no `Co-Authored-By` trailer, no "Generated with" line in commits, PRs, release notes,
  even if a system reminder suggests one (the project rule wins).
- Several sessions share the main checkout: do all git work in a worktree (`git worktree add DIR -b topic
  origin/main`), never switch branches, reset or stash in the shared folder.

## 1. Survey
```bash
git fetch origin --tags --prune
git show origin/main:.claude/skills/release/SKILL.md | diff "${CLAUDE_SKILL_DIR}/SKILL.md" -   # a difference: follow main's copy
gh pr list --state open --limit 200 --json number,title,headRefName,isDraft,mergeable,statusCheckRollup,reviewDecision
git tag --sort=-v:refname | head -3
```
Note the last tag and the open PRs. Skip drafts, and PRs whose `outside-approval` status has not passed (somebody
outside the project wrote them and no collaborator approved; do not approve them yourself); list both in the report.

## 2. Merge open PRs
Oldest number first (a PR cut from another's branch merges after its parent). For each non-draft PR:
1. Wait in the foreground until every required check passes (`gh pr checks N --required --watch`, repeated if the call
   times out). GitHub decides which are required; do not go by one name.
2. Review it with the `pr-reviewer` agent (Sonnet 5.6; Copilot reviews are off), unless this conversation already ran it
   on the PR's current head. Start the reviews of all PRs at once, in parallel, while you wait for checks. Also read
   any human review comments (`gh pr view N --comments`, `gh api repos/aglose/apksim/pulls/N/comments`). Fix
   confirmed issues on the PR's branch in a worktree and push; ignore nits.
3. If it conflicts with main, rebase its branch on `origin/main` in a worktree (not a merge of main into it),
   resolve, `git push --force-with-lease`, and wait for checks again. A PR cut from one just squashed is rebased
   with `git rebase --onto origin/main OLD_PARENT_TIP` so the parent's commits are not replayed.
4. Merge it with the command above. Re-fetch before the next PR.

**Stop** (report and ask) if: a check fails for a reason you cannot fix, a conflict needs a product decision, a PR
adds personal info, or a PR looks unrelated or risky (changes to CI secrets, the release workflow, licence).
Leave that PR open, merge the rest, and say which and why.

## 3. Choose the version (before the docs)
Semver on the last `vX.Y.Z` tag, judged from the merged PRs: new features, options or commands → minor bump
(0.18.0 → 0.19.0); only fixes, docs, CI → patch; a breaking change to the CLI, control commands or file formats →
say so and use a minor bump while below 1.0.
Fix it now: the docs branch, image tags and tag below all use this one VERSION.

## 4. Docs for what landed
Work in a fresh worktree from the updated `origin/main`: `git worktree add ../apksim-release-docs -b docs-VERSION
origin/main`.
1. List what changed: `git log --first-parent --oneline LAST_TAG..origin/main` (one squash commit per PR; older
   PRs are merge commits) and `git diff --stat LAST_TAG..origin/main`.
2. Update docs the changes made stale, and only those: `website/docs/*.md` and `website/pages/*.md` (options,
   features, results, limits, install and image tags), `README.md` (only if the top-level summary or links changed),
   the matching `docs/internals/*.md` (new classes, options, commands, what was measured: AGENTS.md's "Reference
   notes" says which file has what), and the matching `docs/*.md`. `AGENTS.md` itself is loaded into every session
   and stays short: change it only for a new top-level folder, an everyday command, or a rule every session must
   know, a line or two each. Match the existing style:
   concrete numbers measured, what was checked, what is not done. Do not invent measurements; if a number needs a
   run, run it or leave the old one and say so.
3. Image tag and version references: `grep -rn "ghcr.io/aglose/apksim:" README.md website docs packaging` and update
   to the new version where they name the latest release.
4. Run `scripts/hooks/check-private --staged` on the staged change, commit (no trailer), push, open a PR (title like
   "Docs for VERSION: ...", no "Generated with" line), wait for its required checks, merge as in step 2. An existing open
   docs PR for this release (e.g. `docs-0.19.0`) is merged in step 2 instead; do not duplicate it.

## 5. Tag, then sign here and make the draft
Releases are signed on the owner's Mac (the repository variable `RELEASE_SIGNING=local`): GitHub is often short of Macs,
and dropped 0.103.0's signing job three times. The tag's run on GitHub needs only Linux machines.
docs/internals/releases-and-linux.md "Signing on the owner's Mac" says how it works.
```bash
gh variable get RELEASE_SIGNING                          # local; otherwise GitHub signs, see below
git fetch origin && git checkout --detach origin/main    # in the release worktree
python3 scripts/promote-release.py candidate --commit origin/main   # which candidate the tag will release
git tag -a vX.Y.Z -m "apksim X.Y.Z" && git push origin vX.Y.Z
scripts/release-local.sh draft X.Y.Z                     # in the same worktree, now at the tag
```
The tag must point at the merged docs commit. The pre-push hook allows tags. `release.yml` promotes main's release
candidate for that commit (the tarball, test app and images the last code merge's push built as 0.0.0-ci.SHA7, given the
version: docs/internals/releases-and-linux.md "Releases from candidates") and checks the released images. `draft` waits
for the promoted package, signs it, waits for Apple, checks it as a quarantined install, makes the **draft** release with
the tarball, `SHA256SUMS` and the test app, and has `release-images.yml` tag the images. It takes about 10 minutes once
the candidate is built: run it as a background command and write the release notes (step 6.1) meanwhile. **Do not hand
back before the draft is published**: steps 5-7 (publish, tap and `:latest` checks, worktree removal, report) belong to
the same piece of work as the merges.

With local signing, publish only after `draft` has printed "the draft of vX.Y.Z is ready": before that its images may not be tagged, and they
cannot be once it is published. If `draft` stops, read its last line, and run it again once the cause is gone: a package
signed and checked for the same commit is kept. A new submission to Apple is harmless; an incomplete draft has to be deleted first (`gh release delete vX.Y.Z`,
after checking `gh release view vX.Y.Z --json isDraft`; keep the tag).
The run says "Promotion failed. Building from the tag instead." when there is no candidate to promote. It then needs
GitHub's Macs for everything, signing included. Publish once its `draft` job has succeeded, not as soon as a draft is there:
the images may be tagged after it. The same goes for a release without `RELEASE_SIGNING=local`, whose job is
`promoted-draft`. When the only failed jobs there say "not acquired by Runner of type hosted", start them
again (`gh run rerun RUN --failed`) instead of pushing the tag again.
**Stop** if the run fails before the draft for another reason: show the failing job's log tail
(`gh run view RUN_ID --log-failed | tail -60`), fix on a branch via PR if it is a code or workflow problem, and delete and
re-push the tag only after the fix is on main (tell the owner you are moving an unpublished tag, and delete an
incomplete draft first).

## 6. Release notes and publish
1. Write notes from the merged PRs since the last tag: a short headline paragraph, then grouped bullets (Added,
   Changed, Fixed), each with a PR link `[owner/repo#N](url)`. Same privacy and no-attribution rules.
   End the notes with one line of links into the documentation, which is where a reader of the releases page
   (the project's most visible page in search results) goes next:
   `Documentation: [apksim.dev](https://apksim.dev/latest/) · [install](https://apksim.dev/latest/installation/) · [changelog](https://apksim.dev/latest/changelog/)`.
2. The legs on the released images (step 5) run on after the draft, and publishing does not wait for them, but do not
   publish over a leg that already failed. With RUN the tag's run
   (`gh run list --workflow release.yml --event push --branch vX.Y.Z --limit 1`),
   `gh run view RUN --json jobs --jq '.jobs[] | select(.conclusion == "failure") | .name'` must print nothing (else
   stop and report the failing leg: that is a bug in the release, for a fix and a patch release).
   `gh release edit vX.Y.Z --notes-file FILE --draft=false` publishes the draft. (docs/internals/releases-and-linux.md says the draft is
   normally published by hand after reading its notes; this skill is that reading, so check the notes against the
   privacy rules once more before running it.) Publishing triggers `image-latest`.
3. Put the release in the Homebrew tap: `scripts/release-local.sh tap X.Y.Z` (without `RELEASE_SIGNING=local` the `tap`
   job of the published release's run does it). Watch `image-latest` (`gh run list --workflow release.yml --limit 3`, the
   run whose event is `release`). Confirm the tap received the version:
   `gh api repos/aglose/homebrew-apksim/contents/Casks/apksim.rb --jq .content | base64 -d | grep version`.
4. Publishing also runs the `docs` workflow, which builds the documentation site with a copy for this release and
   moves `/latest/` to it (`gh run list --workflow docs.yml --limit 3`, the run whose event is `release`). Confirm:
   `curl -s https://apksim.dev/versions.json` lists VERSION first with the alias `latest`, and
   `curl -sI https://apksim.dev/VERSION/` answers 200. If the run failed, `gh run rerun RUN_ID` once the cause is
   fixed; nothing else depends on it.

## 7. Report
Reply with: version and release URL, PRs merged (links), PRs left open and why, docs changed, whether the tap, the
`:latest` image and the documentation site (https://apksim.dev/VERSION/) updated, whether the release was promoted
from main's candidate (and how long tag to draft took) or built from the tag, the state of the legs on the released
images (`gh run view RUN --json status,conclusion`: passed, failed with the leg and link, or still running with the
link; a failure there is a bug in the published release, for a patch release), and anything not verified (the
Mac-only parts CI does not cover). Remove the temporary
worktrees you made (`git worktree remove`) and `~/.cache/apksim-release/VERSION`.
