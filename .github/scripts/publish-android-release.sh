#!/usr/bin/env bash
# Publishes the Android APK to ONE rolling stable release (default tag
# android-latest): creates it the first time, then replaces its assets, notes
# and tag target on every later build of the default branch. Never creates a
# new release per commit. Two assets of the same APK: openminis.apk (stable
# name, the manual download link never changes) and the in-app updater's
# protocol asset MinisApp-<version>-build<N>-arm64-v8a.apk, whose name
# carries the offered version/build - stale protocol assets from earlier
# builds are deleted on update so the updater can never pick an older one.
# Requires GH_TOKEN, GH_REPO and GITHUB_SHA in the environment;
# VERSION_NAME / VERSION_CODE are optional note details.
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
    echo "Rolling stable release of the OpenMinis Android app, rebuilt from \`feat/model-list-search-from-api\`."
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
    echo "The \`MinisApp-*-build*-arm64-v8a.apk\` asset is the same APK under the"
    echo "name the in-app updater reads; installed builds update from here."
  } > "$NOTES_FILE"
fi

if gh release view "$TAG" --repo "$GH_REPO" >/dev/null 2>&1; then
  echo "Updating rolling stable release $TAG to $GITHUB_SHA"
  # Assets first, then stale protocol assets, then notes, then move the
  # tag: a failure midway leaves the tag pointing at the previous build
  # rather than at a half-updated one.
  gh release upload "$TAG" "$@" --clobber --repo "$GH_REPO"
  # Delete MinisApp-*.apk assets from earlier builds (any that are not one
  # of the assets just uploaded). openminis.apk and anything else stays.
  # This must not fail silently: a stale protocol asset could be picked by
  # the updater over the new one.
  NEW_ASSETS=" $(for asset in "$@"; do basename "$asset"; done | tr '\n' ' ')"
  gh release view "$TAG" --repo "$GH_REPO" --json assets --jq '.assets[].name' |
    while IFS= read -r existing; do
      case "$existing" in
        MinisApp-*.apk)
          case "$NEW_ASSETS" in
            *" $existing "*) ;;
            *)
              echo "Deleting stale protocol asset $existing"
              gh release delete-asset "$TAG" "$existing" --yes --repo "$GH_REPO"
              ;;
          esac
          ;;
      esac
    done
  gh release edit "$TAG" \
    --title "$TITLE" \
    --notes-file "$NOTES_FILE" \
    --prerelease=false \
    --latest=false \
    --target "$GITHUB_SHA" \
    --repo "$GH_REPO"
  gh api --method PATCH "repos/$GH_REPO/git/refs/tags/$TAG" \
    -f "sha=$GITHUB_SHA" -F "force=true" >/dev/null
else
  echo "Creating rolling stable release $TAG at $GITHUB_SHA"
  gh release create "$TAG" "$@" \
    --title "$TITLE" \
    --notes-file "$NOTES_FILE" \
    --latest=false \
    --target "$GITHUB_SHA" \
    --repo "$GH_REPO"
fi

gh release view "$TAG" --repo "$GH_REPO" \
  --json url,tagName,isPrerelease \
  --jq '"Published \(.tagName) (prerelease=\(.isPrerelease)): \(.url)"'
