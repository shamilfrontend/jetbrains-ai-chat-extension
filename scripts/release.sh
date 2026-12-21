#!/usr/bin/env bash
set -euo pipefail

BUMP="${1:-patch}"
if [[ "$BUMP" != "patch" && "$BUMP" != "minor" && "$BUMP" != "major" ]]; then
  echo "Usage: $0 [patch|minor|major]" >&2
  exit 2
fi

cd "$(git -C "$(dirname "$0")" rev-parse --show-toplevel)"

if [[ -n "$(git status --porcelain)" ]]; then
  echo "Working tree is not clean. Commit your changes first:" >&2
  git status --short >&2
  exit 1
fi

LATEST_TAG="$(git describe --tags --abbrev=0 --match 'v*' 2>/dev/null || echo v0.0.0)"
BASE="${LATEST_TAG#v}"
if [[ ! "$BASE" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  echo "Unexpected latest tag: $LATEST_TAG" >&2
  exit 1
fi

IFS=. read -r MAJOR MINOR PATCH <<< "$BASE"
case "$BUMP" in
  major) MAJOR=$((MAJOR + 1)); MINOR=0; PATCH=0 ;;
  minor) MINOR=$((MINOR + 1)); PATCH=0 ;;
  patch) PATCH=$((PATCH + 1)) ;;
esac

NEW_VERSION="${MAJOR}.${MINOR}.${PATCH}"
NEW_TAG="v${NEW_VERSION}"
ARCHIVE="jetbrains-ai-chat-extension-${NEW_VERSION}.zip"

if git rev-parse -q --verify "refs/tags/${NEW_TAG}" >/dev/null; then
  echo "Tag ${NEW_TAG} already exists" >&2
  exit 1
fi

git tag -a "$NEW_TAG" -m "$NEW_TAG"

BUILD_OK=0
cleanup() {
  if [[ "$BUILD_OK" != "1" ]]; then
    echo "Release failed, removing tag ${NEW_TAG}" >&2
    git tag -d "$NEW_TAG" >/dev/null || true
  fi
}
trap cleanup EXIT

./gradlew --console=plain build

if [[ ! -f "build/distributions/${ARCHIVE}" ]]; then
  echo "Expected archive not found: build/distributions/${ARCHIVE}" >&2
  exit 1
fi

keep_latest_dist_archives() {
  local keep="${1:-3}"
  local list total
  list="$(
    find dist -maxdepth 1 -type f -name 'jetbrains-ai-chat-extension-*.zip' -print \
      | while IFS= read -r path; do
          name="${path##*/}"
          ver="${name#jetbrains-ai-chat-extension-}"
          ver="${ver%.zip}"
          if [[ "$ver" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
            printf '%s\t%s\n' "$ver" "$path"
          fi
        done \
      | sort -V \
      | cut -f2
  )"
  total="$(printf '%s\n' "$list" | sed '/^$/d' | wc -l | tr -d ' ')"
  if (( total > keep )); then
    printf '%s\n' "$list" | sed '/^$/d' | head -n "$((total - keep))" | while IFS= read -r old; do
      rm -f "$old"
    done
  fi
}

mkdir -p dist
cp "build/distributions/${ARCHIVE}" "dist/${ARCHIVE}"
keep_latest_dist_archives 3
git add -A -- dist
git commit -m "chore(release): add plugin archive ${NEW_TAG}"
BUILD_OK=1

echo
echo "Released ${NEW_TAG}"
echo "Archive: dist/${ARCHIVE}"
echo "Next: git push origin HEAD --follow-tags"
