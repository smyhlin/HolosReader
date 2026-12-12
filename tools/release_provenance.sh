# Sourced by the release guard and its disposable APK fixtures.
release_build_tools() {
  local dir
  for dir in "${ANDROID_HOME:?}"/build-tools/*; do
    [[ ${dir##*/} =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || continue
    [[ -x $dir/apksigner && -x $dir/aapt && -x $dir/aapt2 ]] || continue
    printf '%s\n' "$dir"
  done | sort -V | tail -n 1
}

# Build Tools 36 numbers signers; 37 labels a single signer by signature scheme.
# Count all certificate SHA-256 records, including unknown or malformed ones.
release_signer_digest() {
  local line digest='' pattern='^(Signer #1|V2 Signer:|V3\.0 Signer:) certificate SHA-256 digest: ([0-9a-fA-F]{64})$'
  while IFS= read -r line; do
    [[ $line == *'certificate SHA-256 digest'* ]] || continue
    [[ -z $digest && $line =~ $pattern ]] || return 1
    digest=${BASH_REMATCH[2]}
  done
  [[ -n $digest ]] || return 1
  printf '%s\n' "${digest,,}"
}
