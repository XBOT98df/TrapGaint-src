#!/usr/bin/env bash
#
# Move TrapGaint's source into a private repo while keeping the public repo
# alive purely as a release host, so shipped clients keep auto-updating.
#
# Shipped binaries have their updater URL compiled in:
#   https://github.com/XBOT98df/TrapGaint/releases/latest/download/latest.json
# That URL must keep resolving, which is why the public repo keeps its name and
# its releases; only the source and the history behind it are removed.
#
# Run with no arguments for a dry run. Pass --apply to actually push.
#
set -euo pipefail

PUBLIC_REPO="XBOT98df/TrapGaint"
PRIVATE_REPO="XBOT98df/TrapGaint-src"
APPLY=0

[ "${1:-}" = "--apply" ] && APPLY=1

say() { printf '\n\033[1m==> %s\033[0m\n' "$*"; }
run() {
  if [ "$APPLY" -eq 1 ]; then
    echo "+ $*"
    "$@"
  else
    echo "  [dry-run] $*"
  fi
}

if [ "$APPLY" -eq 0 ]; then
  say "DRY RUN - nothing will be pushed. Re-run with --apply to execute."
fi

# ---------------------------------------------------------------------------
say "Preflight"
# ---------------------------------------------------------------------------
gh auth status >/dev/null 2>&1 || {
  echo "gh is not authenticated. Run: gh auth refresh -h github.com" >&2
  exit 1
}

if [ -n "$(git status --porcelain)" ]; then
  echo "Working tree is dirty. Commit or stash first." >&2
  exit 1
fi

git remote get-url public >/dev/null 2>&1 || \
  git remote add public "https://github.com/${PUBLIC_REPO}.git"

# ---------------------------------------------------------------------------
say "1. Create the private source repo and push everything to it"
# ---------------------------------------------------------------------------
if gh repo view "$PRIVATE_REPO" >/dev/null 2>&1; then
  echo "  $PRIVATE_REPO already exists, reusing it"
else
  run gh repo create "$PRIVATE_REPO" --private \
    --description "TrapGaint launcher source (private)"
fi

git remote get-url private >/dev/null 2>&1 || \
  git remote add private "https://github.com/${PRIVATE_REPO}.git"

run git push private "+refs/heads/*:refs/heads/*"
run git push private "+refs/tags/*:refs/tags/*"

# ---------------------------------------------------------------------------
say "2. Secrets the private repo needs in order to publish releases"
# ---------------------------------------------------------------------------
cat <<'EOF'
  Set these on the PRIVATE repo (Settings -> Secrets -> Actions):

    RELEASES_TOKEN                     <- NEW, see below
    TAURI_SIGNING_PRIVATE_KEY          <- copy from the old public repo
    TAURI_SIGNING_PRIVATE_KEY_PASSWORD <- copy from the old public repo

  RELEASES_TOKEN is a fine-grained PAT scoped to ONLY XBOT98df/TrapGaint with
  "Contents: Read and write". It is what lets the private repo's workflow
  create releases in the public repo. Create it at:
    https://github.com/settings/personal-access-tokens/new

  Then:
    gh secret set RELEASES_TOKEN --repo XBOT98df/TrapGaint-src
    gh secret set TAURI_SIGNING_PRIVATE_KEY --repo XBOT98df/TrapGaint-src
    gh secret set TAURI_SIGNING_PRIVATE_KEY_PASSWORD --repo XBOT98df/TrapGaint-src

  The Tauri signing key CANNOT be regenerated: it is the key the pubkey in
  src-tauri/tauri.conf.json was derived from. Lose it and every installed
  client rejects all future updates. Confirm you still have it before step 3.
EOF

if [ "$APPLY" -eq 1 ]; then
  read -r -p $'\nSecrets are set and the signing key is safe? [y/N] ' ok
  [ "$ok" = "y" ] || { echo "Stopping before the destructive step."; exit 0; }
fi

# ---------------------------------------------------------------------------
say "3. Strip source + history from the public repo, keep its releases"
# ---------------------------------------------------------------------------
# Build a single orphan commit containing only a README, without disturbing
# the working tree.
README_TMP="$(mktemp)"
trap 'rm -f "$README_TMP"' EXIT
cat > "$README_TMP" <<'EOF'
# TrapGaint

Download the launcher from the [latest release](https://github.com/XBOT98df/TrapGaint/releases/latest).

**Windows:** run the `.msi` installer.
**macOS:** run the `.pkg` installer. If macOS blocks it:

```bash
xattr -cr /Applications/TrapGaint.app
```

Verify your download against `SHA256SUMS.txt` on the release.

This repository hosts release downloads only. The launcher source is not public.
EOF

BLOB="$(git hash-object -w "$README_TMP")"
TREE="$(printf '100644 blob %s\tREADME.md\n' "$BLOB" | git mktree)"
ORPHAN="$(echo 'TrapGaint releases' | git commit-tree "$TREE")"
echo "  orphan commit: $ORPHAN"

# Replace the default branch. Everything reachable only from the old main
# stops being reachable.
run git push --force public "${ORPHAN}:refs/heads/main"

# Retarget every tag onto the orphan commit. Tags are separate refs: leaving
# them alone would keep the full source browsable at /tree/v1.3.2, but DELETING
# them would orphan the GitHub releases hanging off them. Retargeting keeps the
# releases and their assets while dropping the source.
for tag in $(git tag); do
  run git push --force public "${ORPHAN}:refs/tags/${tag}"
done

# Drop any other branches left on the public repo.
for ref in $(git ls-remote --heads public | awk '{print $2}' | sed 's#refs/heads/##'); do
  [ "$ref" = "main" ] && continue
  run git push public ":refs/heads/${ref}"
done

# ---------------------------------------------------------------------------
say "4. Manual follow-ups on the public repo"
# ---------------------------------------------------------------------------
cat <<'EOF'
  - Settings -> disable Issues, Wiki, Projects, Discussions.
  - Settings -> Actions -> Disable actions (it builds nothing now).
  - Check the Forks tab. Forks made before today still hold the full source
    and history; a force-push cannot reach them. Existing forks are the one
    leak this migration cannot close.
  - Old commits may stay reachable by raw SHA for a while. To have them purged
    outright, ask GitHub Support to run gc on the repo.
EOF

say "Done. Verify with:"
echo "  curl -sI https://github.com/${PUBLIC_REPO}/releases/latest/download/latest.json | head -1"
echo "  # expect a 302, not a 404 - that is the URL every installed client polls"
