#!/usr/bin/env bash
# Publishes the Android APK to ONE rolling prerelease (default tag
# android-latest): creates it the first time, then replaces its asset, notes
# and tag target on every later build of the default branch. Never creates a
# new release per commit, and the asset name stays stable so the download
# link never changes. Requires GH_TOKEN, GH_REPO and GITHUB_SHA in the
# environment; VERSION_NAME / VERSION_CODE are optional note details.
set -euo pipefail

TAG="${RELEASE_TAG:-android-latest}"
TITLE="${RELEASE_TITLE:-OpenMinis Android (latest)}"
: "${GH_REPO:?GH_REPO is required}"
: "${GITHUB_SHA:?GITHUB_SHA is required}"
if [ "$#" -lt 1 ]; then
  echo "::error::No APK asset given to publish."
  exit 1
fi
for asset in "$@"; do
  if [ ! -f "$asset" ]; then
    echo "::error::APK asset not found: $asset"
    exit 1
  fi
done

NOTES_FILE="${RELEASE_NOTES_FILE:-}"
if [ -z "$NOTES_FILE" ]; then
  NOTES_FILE="$(mktemp)"
  trap 'rm -f "$NOTES_FILE"' EXIT
  {
    echo "Rolling prerelease of the OpenMinis Android app, rebuilt from \`feat/model-list-search-from-api\`."
    echo
    if [ -n "${VERSION_NAME:-}" ]; then
      echo "- Version: \`$VERSION_NAME\` (versionCode ${VERSION_CODE:-?})"
    fi
    echo "- Commit: \`$GITHUB_SHA\`"
    echo "- Built (UTC): $(date -u '+%Y-%m-%d %H:%M')"
    if [ -n "${GITHUB_RUN_ID:-}" ]; then
      echo "- Workflow run: https://github.com/$GH_REPO/actions/runs/$GITHUB_RUN_ID"
    fi
    echo "- The CI build carries the \`.ci\` application-id suffix, so it installs"
    echo "  side-by-side with the production app, signed with the fork's fixed"
    echo "  release keystore, so each build installs over the previous CI build."
    echo
    echo "Download \`openminis.apk\` below — the asset name and this release URL"
    echo "stay the same for every build; only the APK inside is replaced."
  } > "$NOTES_FILE"
fi

if gh release view "$TAG" --repo "$GH_REPO" >/dev/null 2>&1; then
  echo "Updating rolling prerelease $TAG to $GITHUB_SHA"
  # Asset first, then notes, then move the tag: a failure midway leaves the
  # tag pointing at the previous build rather than at a half-updated one.
  gh release upload "$TAG" "$@" --clobber --repo "$GH_REPO"
  gh release edit "$TAG" \
    --title "$TITLE" \
    --notes-file "$NOTES_FILE" \
    --prerelease \
    --latest=false \
    --target "$GITHUB_SHA" \
    --repo "$GH_REPO"
  gh api --method PATCH "repos/$GH_REPO/git/refs/tags/$TAG" \
    -f "sha=$GITHUB_SHA" -F "force=true" >/dev/null
else
  echo "Creating rolling prerelease $TAG at $GITHUB_SHA"
  gh release create "$TAG" "$@" \
    --title "$TITLE" \
    --notes-file "$NOTES_FILE" \
    --prerelease \
    --latest=false \
    --target "$GITHUB_SHA" \
    --repo "$GH_REPO"
fi

gh release view "$TAG" --repo "$GH_REPO" \
  --json url,tagName,isPrerelease \
  --jq '"Published \(.tagName) (prerelease=\(.isPrerelease)): \(.url)"'
