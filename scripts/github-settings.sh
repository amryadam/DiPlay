#!/usr/bin/env bash
# github-settings.sh: sets how this repository on GitHub takes a pull request, then prints what GitHub holds.
#
#   github-settings.sh [--repo OWNER/NAME]
#
# The settings, which the sequential feature -> dev -> main flow depends on:
#   default_branch          main   main is the default branch (required by GitHub's commit/PR lookup and alarm)
#   allow_merge_commit      true   "Create a merge commit" is the one way a pull request is merged
#   allow_squash_merge      false  squash merging is off: it would rewrite a branch's commits into one
#   allow_rebase_merge      false  rebase merging is off, for the same reason
#   delete_branch_on_merge  false  kept off so GitHub never deletes dev when a dev -> main pull request is merged
#
# It makes one call to the GitHub API and prints "repository=OWNER/NAME" and then the five values as GitHub answers them,
# "name=value" one to a line. It fails, naming every mismatched setting, when GitHub holds another value than requested.
#
# The repository is read from --repo, else GITHUB_REPOSITORY, else gh repo view for the current directory.
#
# Exit status: 0 when GitHub holds all five values, 1 when it does not or refused the change, 64 when the script cannot
# run (bad arguments, no repository name, missing gh or jq).
set -euo pipefail
export LC_ALL=C

readonly SCRIPT=github-settings.sh

# Format: FLAG:NAME=VALUE where FLAG is 'f' (string) or 'F' (typed boolean/number).
readonly SETTINGS='f:default_branch=main
F:allow_merge_commit=true
F:allow_squash_merge=false
F:allow_rebase_merge=false
F:delete_branch_on_merge=false'

FAILED=0
ERR_FILE=''

trap 'if [[ -n ${ERR_FILE-} ]]; then rm -f "$ERR_FILE"; fi' EXIT

fail() {
  printf '%s: %s: %s\n' "$SCRIPT" "$1" "$2" >&2
  FAILED=1
}

cannot() {
  printf '%s: %s: %s\n' "$SCRIPT" "$1" "$2" >&2
  exit 64
}

usage() {
  sed -n -e '1d' -e '/^#/!q' -e 's/^# \{0,1\}//p' "${BASH_SOURCE[0]}"
}

one_line() {
  tr '\n' ' ' <"$1" | sed 's/ *$//'
}

main() {
  local repo='' flag pair name want have answer hint
  local args=()

  while (( $# )); do
    case $1 in
      -h | --help)
        usage
        exit 0
        ;;
      --repo)
        (( $# >= 2 )) || cannot usage "--repo requires OWNER/NAME"
        repo=$2
        shift 2
        ;;
      --repo=*)
        repo=${1#--repo=}
        shift
        ;;
      *)
        cannot usage "unexpected argument '$1'; usage: github-settings.sh [--repo OWNER/NAME]"
        ;;
    esac
  done

  command -v jq >/dev/null 2>&1 || cannot usage "jq is needed and is not installed"
  command -v gh >/dev/null 2>&1 || cannot usage "gh is needed and is not installed"
  ERR_FILE="$(mktemp)"

  if [[ -z $repo ]]; then
    repo=${GITHUB_REPOSITORY-}
  fi
  if [[ -z $repo ]]; then
    repo="$(gh repo view --json nameWithOwner -q .nameWithOwner 2>"$ERR_FILE")" ||
      cannot repository "cannot tell which repository this is, and GITHUB_REPOSITORY is not set: $(one_line "$ERR_FILE")"
  fi
  [[ $repo =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]] ||
    cannot repository "'$repo' is not a repository name of the form OWNER/NAME"

  while IFS=':' read -r flag pair; do
    [[ -n $flag ]] || continue
    args+=("-$flag" "$pair")
  done <<<"$SETTINGS"

  if ! answer="$(gh api -X PATCH "repos/$repo" "${args[@]}" 2>"$ERR_FILE")"; then
    printf '%s: github: GitHub refused the change to %s: %s\n' "$SCRIPT" "$repo" "$(one_line "$ERR_FILE")" >&2
    exit 1
  fi

  printf 'repository=%s\n' "$repo"
  while IFS=':' read -r flag pair; do
    [[ -n $flag ]] || continue
    name=${pair%%=*}
    want=${pair#*=}
    if ! have="$(jq -r --arg k "$name" 'if type == "object" then (.[$k] | tostring) else error("not an object") end' <<<"$answer" 2>"$ERR_FILE")"; then
      printf '%s: github: the answer of GitHub is not a repository: %s\n' "$SCRIPT" "$(one_line "$ERR_FILE")" >&2
      exit 1
    fi
    printf '%s=%s\n' "$name" "$have"
    if [[ $have != "$want" ]]; then
      hint=''
      if [[ $have == null ]]; then
        hint=" (the answer has no such setting; the token may lack admin rights on $repo)"
      fi
      fail "$name" "GitHub holds $have, not $want$hint"
    fi
  done <<<"$SETTINGS"
  exit "$FAILED"
}

main "$@"
