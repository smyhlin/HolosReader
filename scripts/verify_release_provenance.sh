#!/usr/bin/env bash
set -euo pipefail

die() { echo "PROVENANCE_ERROR: $*" >&2; exit 1; }

VERSION_NAME="${1:?usage: verify_release_provenance.sh <versionName> [ref] [head_sha] [--github [assets_dir]]}"
RELEASE_REF="${2:-${GITHUB_REF:-}}"
HEAD_SHA="${3:-${GITHUB_SHA:-$(git rev-parse HEAD)}}"
MODE="${4:-}"
ASSETS_DIR="${5:-}"
VERSION_PATTERN='(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)'
TAG="v${VERSION_NAME}"

read_version_name() { sed -nE 's/^[[:space:]]*versionName = "([^"]+)"$/\1/p'; }
read_version_code() { sed -nE 's/^[[:space:]]*versionCode = ([0-9]+)$/\1/p'; }
valid_code() { [[ "$1" =~ ^[1-9][0-9]{0,9}$ ]] && (( $1 <= 2100000000 )); }
digest() { sha256sum "$1" | cut -d ' ' -f 1; }

[[ "$VERSION_NAME" =~ ^${VERSION_PATTERN}$ ]] || die "invalid versionName '$VERSION_NAME'"
[[ "$RELEASE_REF" == refs/heads/main ]] || die "release build disallowed on ref '$RELEASE_REF'"
[[ "$HEAD_SHA" =~ ^[a-f0-9]{40}$ && "$(git rev-parse HEAD)" == "$HEAD_SHA" ]] ||
  die "checkout HEAD does not match the requested full commit SHA"
git diff --quiet HEAD -- || die "tracked checkout differs from the release commit"

source_config=$(git show "${HEAD_SHA}:app/build.gradle.kts")
[[ "$(read_version_name <<< "$source_config")" == "$VERSION_NAME" ]] ||
  die "versionName differs from the version pinned in source"
VERSION_CODE=$(read_version_code <<< "$source_config")
valid_code "$VERSION_CODE" || die "invalid source versionCode"

if [[ -z "$MODE" ]]; then
  refs=$(git show-ref --tags --dereference || [[ "$?" == 1 ]])
else
  [[ "$MODE" == --github ]] || die "unknown mode '$MODE'"
  # Checkout doesn't persist credentials; this Reader repository is public.
  refs=$(git ls-remote origin refs/heads/main 'refs/tags/v*')
  current_main=$(awk '$2 == "refs/heads/main" { print $1 }' <<< "$refs")
  [[ "$current_main" == "$HEAD_SHA" ]] || die "checkout is not the current origin/main tip"
fi

# Peel annotated tags; the workflow never creates or moves a Git tag itself.
tag_commit() {
  awk -v ref="refs/tags/$1" '
    $2 == ref { direct = $1 }
    $2 == ref "^{}" { peeled = $1 }
    END { print (peeled ? peeled : direct) }
  ' <<< "$refs"
}
existing_commit=$(tag_commit "$TAG")
[[ -z "$existing_commit" || "$existing_commit" == "$HEAD_SHA" ]] ||
  die "existing tag '$TAG' points to $existing_commit; bump versionName"

# v6.0.1 was the final release with a CI-derived versionCode (published run 7).
previous_tag=v6.0.1
previous_code=17
latest_other=$(awk -v tag="$TAG" '
  $2 ~ /^refs\/tags\/v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$/ {
    sub("^refs/tags/", "", $2)
    if ($2 != tag) print $2
  }
' <<< "$refs" | sort -V | tail -n 1)
if [[ -n "$latest_other" && "$(printf '%s\n' "$previous_tag" "$latest_other" | sort -V | tail -n 1)" != "$previous_tag" ]]; then
  previous_tag=$latest_other
  previous_config=$(git show "$(tag_commit "$previous_tag"):app/build.gradle.kts")
  [[ "$(read_version_name <<< "$previous_config")" == "${previous_tag#v}" ]] ||
    die "$previous_tag does not identify its source version"
  previous_code=$(read_version_code <<< "$previous_config")
  valid_code "$previous_code" || die "invalid versionCode at $previous_tag"
fi
[[ "$TAG" != "$previous_tag" && "$(printf '%s\n' "$previous_tag" "$TAG" | sort -V | tail -n 1)" == "$TAG" ]] ||
  die "$TAG must be newer than $previous_tag"
(( VERSION_CODE > previous_code )) ||
  die "versionCode $VERSION_CODE must exceed $previous_code ($previous_tag)"

if [[ -z "$MODE" ]]; then
  echo "PROVENANCE_OK: $TAG ($VERSION_CODE) at $HEAD_SHA"
  exit 0
fi

api_path="repos/${GITHUB_REPOSITORY:?GitHub repository is required}/releases"
require_draft() {
  jq -e --arg tag "$TAG" --arg sha "$HEAD_SHA" '
    .tag_name == $tag and .draft == true and .published_at == null and .target_commitish == $sha
  ' >/dev/null <<< "$1" || die "$TAG already exists and is published or targets a different commit"
}

# The authenticated release list includes drafts, even before the Git tag exists.
existing=$(gh api --paginate "${api_path}?per_page=100" |
  jq -cer -s --arg tag "$TAG" --arg version "^v${VERSION_PATTERN}$" '
    [ .[][] ] as $releases |
    if any($releases[]; .draft and .tag_name != $tag and (.tag_name | test($version))) then
      error("another versioned draft is still open; resolve it before staging a new version")
    else
      [ $releases[] | select(.tag_name == $tag) ] |
      if length > 1 then error("multiple releases for the requested tag") else .[0] // "" end
    end
  ')
if [[ -n "$existing" ]]; then
  require_draft "$existing"
fi
echo "PROVENANCE_OK: $TAG ($VERSION_CODE) at $HEAD_SHA"
[[ -n "$ASSETS_DIR" ]] || exit 0

arm64="HolosReader-${TAG}-arm64-v8a.apk"
universal="HolosReader-${TAG}-universal.apk"
assets=("$arm64" "$universal" SHA256SUMS SOURCE.json)
notes=$(awk -v heading="## $TAG" '
  $0 == heading { found = 1; next }
  /^## / && found { exit }
  found { print }
  END { if (!found) exit 1 }
' CHANGELOG.md) || die "missing changelog section for $TAG"
[[ -n "${notes//[[:space:]]/}" ]] || die "empty changelog section for $TAG"
(
  cd "$ASSETS_DIR"
  [[ -s "$arm64" && -s "$universal" ]] || die "missing release APKs"
  sha256sum "$arm64" "$universal" > SHA256SUMS
  {
    read -r arm_hash _
    read -r universal_hash _
  } < SHA256SUMS
  jq -n --arg tag "$TAG" --arg commit "$HEAD_SHA" --arg versionName "$VERSION_NAME" \
    --argjson versionCode "$VERSION_CODE" --arg arm64 "$arm64" --arg universal "$universal" \
    --arg armHash "$arm_hash" --arg universalHash "$universal_hash" \
    --arg sumsHash "$(digest SHA256SUMS)" '
    {tag: $tag, commit: $commit, versionName: $versionName, versionCode: $versionCode,
     sha256: {($arm64): $armHash, ($universal): $universalHash, SHA256SUMS: $sumsHash}}
  ' > SOURCE.json
)

hashes=$(jq -c --arg source "$(digest "${ASSETS_DIR}/SOURCE.json")" '.sha256 + {"SOURCE.json": $source}' \
  "${ASSETS_DIR}/SOURCE.json")
asset_digest() { jq -er --arg name "$1" '"sha256:" + .[$name]' <<< "$hashes"; }

if [[ -n "$existing" ]]; then
  id=$(jq -er .id <<< "$existing")
  uploaded=$(gh api --paginate "${api_path}/${id}/assets?per_page=100" | jq -ces add)
  [[ "$(jq length <<< "$uploaded")" == "${#assets[@]}" ]] ||
    die "$TAG has an incomplete or unexpected draft asset set; review it manually"
  for name in "${assets[@]}"; do
    jq -e --arg name "$name" --arg digest "$(asset_digest "$name")" '
      any(.[]; .name == $name and .state == "uploaded" and .digest == $digest)
    ' >/dev/null <<< "$uploaded" || die "$TAG draft asset differs or has no digest: $name"
  done
  echo "Verified existing draft; no remote changes."
  exit 0
fi

body=$(printf '%s\n\n%s\n\n%s\n' "$notes" \
  "**Which APK?** Use \`$arm64\` on most modern Android phones, or \`$universal\` if unsure. Android 10 or newer is required. Existing installs can check for a published update in **Menu → About → Check for updates**." \
  "Verify downloads with \`SHA256SUMS\`. The build source and asset hashes are recorded in \`SOURCE.json\`.")
draft=$(jq -n --arg tag "$TAG" --arg sha "$HEAD_SHA" --arg body "$body" '
  {tag_name: $tag, target_commitish: $sha, name: ("HolosReader " + $tag), body: $body, draft: true}
' | gh api -X POST "$api_path" --input -)
require_draft "$draft"
id=$(jq -er '.id | select(type == "number")' <<< "$draft")
upload_url=$(jq -er .upload_url <<< "$draft")
[[ "$upload_url" == "https://uploads.github.com/${api_path}/${id}/assets{?name,label}" ]] ||
  die "unexpected upload endpoint for $TAG"
for name in "${assets[@]}"; do
  require_draft "$(gh api "${api_path}/${id}")"
  # POST only to the new release ID. The API refuses duplicate asset names.
  curl --silent --show-error --fail-with-body --config - \
    -H 'Content-Type: application/octet-stream' --data-binary "@${ASSETS_DIR}/${name}" \
    "${upload_url%%\{*}?name=${name}" <<< "header = \"Authorization: Bearer ${GH_TOKEN:?}\"" |
    jq -e --arg name "$name" --arg digest "$(asset_digest "$name")" '
      .name == $name and .state == "uploaded" and .digest == $digest
    ' >/dev/null
done
echo "Created draft $TAG at $HEAD_SHA; publication requires maintainer review."
