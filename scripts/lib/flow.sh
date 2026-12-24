# shellcheck shell=bash
# Shared helpers for the single-repo sequential git flow (feature -> dev -> main).
# Source this file; it sets no shell options and prints nothing on source.

# Valid work branch (targets dev or main).
FLOW_BRANCH_RE='^(feature|fix|chore|docs|hotfix)/([0-9]+-)?[a-z0-9]+(-[a-z0-9]+)*$'

# Valid work branch targeting dev.
FLOW_WORK_DEV_RE='^(feature|fix|chore|docs)/([0-9]+-)?[a-z0-9]+(-[a-z0-9]+)*$'

# Stable SemVer release tag.
FLOW_TAG_RE='^v[0-9]+\.[0-9]+\.[0-9]+$'

# Stable or pre-release SemVer tag.
# shellcheck disable=SC2034
FLOW_SEMVER_RE='^v[0-9]+\.[0-9]+\.[0-9]+(-[A-Za-z0-9.-]+)?$'

# Subject git writes for a merge into dev.
FLOW_DEV_MERGE_RE="^Merge (remote-tracking )?branch '.+' into dev\$"

# flow_branch_ok NAME: exit 0 if NAME is a valid work branch.
flow_branch_ok() {
  [[ ${1-} =~ $FLOW_BRANCH_RE ]]
}

# flow_work_dev_ok NAME: exit 0 if NAME is a valid feature|fix|chore|docs branch targeting dev.
flow_work_dev_ok() {
  [[ ${1-} =~ $FLOW_WORK_DEV_RE ]]
}

# flow_is_dev_merge_subject SUBJECT: exit 0 if SUBJECT is the subject of a merge into dev.
flow_is_dev_merge_subject() {
  [[ ${1-} =~ $FLOW_DEV_MERGE_RE ]]
}

# flow_newest_tag [EXCLUDE_RANGE]: prints the highest stable vMAJOR.MINOR.PATCH tag
# ordered by version, skipping tags on commits inside EXCLUDE_RANGE (must contain "..").
# Returns 1 when no tag qualifies, 2 when EXCLUDE_RANGE is invalid.
flow_newest_tag() {
  local exclude="${1-}" excluded='' tag sha
  if [[ -n $exclude ]]; then
    [[ $exclude == *..* ]] || return 2
    excluded="$(git rev-list "$exclude")" || return 2
  fi
  while IFS= read -r tag; do
    [[ $tag =~ $FLOW_TAG_RE ]] || continue
    if [[ -n $excluded ]]; then
      sha="$(git rev-parse --verify --quiet "refs/tags/$tag^{commit}")" || continue
      if grep -qxF "$sha" <<<"$excluded"; then continue; fi
    fi
    printf '%s\n' "$tag"
    return 0
  done < <(git tag --list 'v*' --sort=-v:refname)
  return 1
}

# flow_live_refs REF...: prints each REF that resolves to an existing commit, in order. Always exits 0.
flow_live_refs() {
  local ref
  for ref in "$@"; do
    if git rev-parse --verify --quiet "$ref^{commit}" >/dev/null; then
      printf '%s\n' "$ref"
    fi
  done
  return 0
}

# flow_non_merge_dev_commits MAIN_REF DEV_REF [EXCEPTIONS_FILE]:
# Prints non-merge first-parent SHAs in MAIN_REF..DEV_REF not listed as the first token of a
# non-comment line in EXCEPTIONS_FILE. Returns 2 if MAIN_REF or DEV_REF cannot be resolved.
flow_non_merge_dev_commits() {
  local main_ref=${1-} dev_ref=${2-} exceptions_file=${3-}
  local main_sha dev_sha new_set exceptions='' line token sha _p1 second_parent _rest

  main_sha="$(git rev-parse --verify --quiet "$main_ref^{commit}")" || return 2
  dev_sha="$(git rev-parse --verify --quiet "$dev_ref^{commit}")" || return 2

  new_set="$(git rev-list "$main_sha..$dev_sha")"
  [[ -n $new_set ]] || return 0

  if [[ -n $exceptions_file && -r $exceptions_file ]]; then
    while IFS= read -r line || [[ -n $line ]]; do
      line="${line%$'\r'}"
      token=''
      read -r token _ <<<"$line" || true
      if [[ -z $token || $token == \#* ]]; then continue; fi
      exceptions+="$token"$'\n'
    done <"$exceptions_file"
  fi

  while read -r sha _p1 second_parent _rest; do
    if [[ $'\n'$new_set$'\n' != *$'\n'"$sha"$'\n'* ]]; then continue; fi
    if [[ -n $second_parent ]]; then continue; fi
    if [[ -n $exceptions && $'\n'$exceptions == *$'\n'"$sha"$'\n'* ]]; then continue; fi
    printf '%s\n' "$sha"
  done < <(git rev-list --first-parent --parents "$dev_sha" --not "$main_sha")
  return 0
}

# flow_hotfix_dev_merge_details BRANCH COMMIT...:
# When BRANCH is hotfix/*, prints one explanation line per COMMIT that would bring dev
# (its tip, its non-main first-parent history, or a "Merge ... into dev" merge commit)
# into the hotfix branch. Prints nothing when allowed; always returns 0.
flow_hotfix_dev_merge_details() {
  local branch=${1-} raw commit ref main_ref revs dev_tips='' dev_fp='' dev_revs dev_new dsha
  local new_commits sha parents subject _p1 second_parent _rest hit
  shift
  if [[ $branch != hotfix/* ]]; then return 0; fi

  local mains=() devs=()
  while IFS= read -r ref; do
    [[ -n $ref ]] && mains+=("$ref")
  done < <(flow_live_refs refs/remotes/origin/main refs/heads/main)
  while IFS= read -r ref; do
    [[ -n $ref ]] && devs+=("$ref")
  done < <(flow_live_refs refs/heads/dev refs/remotes/origin/dev)

  if (( ${#devs[@]} > 0 )); then
    for ref in "${devs[@]}"; do
      dsha="$(git rev-parse --verify --quiet "$ref^{commit}")" || continue
      dev_tips+="$dsha"$'\n'
      dev_revs="$dsha"
      if (( ${#mains[@]} > 0 )); then
        for main_ref in "${mains[@]}"; do
          dev_revs+=$'\n'"^$main_ref"
        done
      fi
      dev_new="$(git rev-list --stdin <<<"$dev_revs")"
      if [[ -n $dev_new ]]; then
        while IFS= read -r sha; do
          if [[ $'\n'$dev_new$'\n' == *$'\n'"$sha"$'\n'* ]]; then
            dev_fp+="$sha"$'\n'
          fi
        done < <(git rev-list --first-parent --stdin <<<"$dev_revs")
      fi
    done
  fi

  for raw in "$@"; do
    commit="$(git rev-parse --verify --quiet "$raw^{commit}")" || continue
    revs="$commit"
    if (( ${#mains[@]} > 0 )); then
      for ref in "${mains[@]}"; do
        revs+=$'\n'"^$ref"
      done
    fi
    new_commits="$(git rev-list --stdin <<<"$revs")"
    if [[ -z $new_commits ]]; then continue; fi

    if [[ -n $dev_tips && $'\n'$dev_tips == *$'\n'"$commit"$'\n'* ]]; then
      printf '%s\n' "${commit:0:7} is dev itself; hotfix branches must never merge dev. Undo with git merge --abort"
      continue
    fi

    hit=''
    if [[ -n $dev_fp ]]; then
      while IFS= read -r sha; do
        if [[ $'\n'$dev_fp == *$'\n'"$sha"$'\n'* ]]; then
          hit="${sha:0:7}"
          break
        fi
      done <<<"$new_commits"
    fi
    if [[ -n $hit ]]; then
      printf '%s\n' "the history of ${commit:0:7} contains dev commit $hit (not in main); hotfix branches must not take in dev history. Undo with git merge --abort"
      continue
    fi

    while IFS=$'\x1f' read -r sha parents subject; do
      second_parent=''
      read -r _p1 second_parent _rest <<<"$parents" || true
      if [[ -n $second_parent ]] && flow_is_dev_merge_subject "$subject"; then
        hit="${sha:0:7} \"$subject\""
        break
      fi
    done < <(git -c log.showSignature=false log --no-color --format=$'%H\x1f%P\x1f%s' --stdin <<<"$revs")
    if [[ -n $hit ]]; then
      printf '%s\n' "the history of ${commit:0:7} holds $hit, so merging it into $branch would pull in dev's merges. Undo with git merge --abort"
    fi
  done
  return 0
}
