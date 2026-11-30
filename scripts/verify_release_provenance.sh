#!/usr/bin/env bash
set -euo pipefail

VERSION_NAME="${1:?usage: verify_release_provenance.sh <versionName> [ref] [head_sha]}"
RELEASE_REF="${2:-${GITHUB_REF:-}}"
HEAD_SHA="${3:-$(git rev-parse HEAD)}"

if [[ ! "$VERSION_NAME" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  echo "PROVENANCE_ERROR: invalid versionName '$VERSION_NAME'" >&2
  exit 1
fi

if [[ "$RELEASE_REF" != "refs/heads/main" ]]; then
  echo "PROVENANCE_ERROR: release build disallowed on ref '$RELEASE_REF' (only refs/heads/main is permitted)" >&2
  exit 1
fi

TAG="v${VERSION_NAME}"
if git rev-parse -q --verify "refs/tags/${TAG}" >/dev/null 2>&1; then
  TAG_COMMIT="$(git rev-list -n 1 "refs/tags/${TAG}")"
  if [[ "$TAG_COMMIT" != "$HEAD_SHA" ]]; then
    echo "PROVENANCE_ERROR: existing tag '${TAG}' resolves to ${TAG_COMMIT}, but checkout HEAD is ${HEAD_SHA}. Bump versionName before releasing." >&2
    exit 1
  fi
  echo "PROVENANCE_OK: same-commit draft retry for ${TAG} (${HEAD_SHA})"
else
  echo "PROVENANCE_OK: new release tag ${TAG} for ${HEAD_SHA}"
fi
