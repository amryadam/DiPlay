#!/usr/bin/env bash
# labels.sh: creates or updates the standard issue label scheme, then deletes GitHub
# default labels this scheme replaces unless an issue still uses them.
#
#   labels.sh [--repo OWNER/NAME]
#
# Safe to run again: --force updates existing labels, and default labels still referenced
# by any open or closed issue are preserved.
set -euo pipefail
export LC_ALL=C

readonly SCRIPT=labels.sh
ERR_FILE=''

# Overridable via environment (AREA_LABELS_CSV) or template rendering.
_env_area_labels="${AREA_LABELS_CSV-}"
AREA_LABELS_CSV='core,ci,docs,car'
if [[ -n $_env_area_labels ]]; then
  AREA_LABELS_CSV="$_env_area_labels"
fi
_unrendered_area_marker='@@''AREA_LABELS@@'
if [[ -z $AREA_LABELS_CSV || $AREA_LABELS_CSV == "$_unrendered_area_marker" ]]; then
  AREA_LABELS_CSV='core,ci,docs'
fi

trap 'if [[ -n ${ERR_FILE-} ]]; then rm -f "$ERR_FILE"; fi' EXIT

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

label() {
  gh label create "$1" --repo "$REPO" --color "$2" --description "$3" --force
}

main() {
  local repo='' rest item short_area existing old used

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
        cannot usage "unexpected argument '$1'; usage: labels.sh [--repo OWNER/NAME]"
        ;;
    esac
  done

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

  REPO="$repo"

  # type
  label "type:bug"              d73a4a "Something does not work as documented"
  label "type:feature"          a2eeef "New behaviour a user or a client can see"
  label "type:task"             c5def5 "Work with no new behaviour"
  label "type:docs"             0075ca "A reference document is wrong or missing"

  # priority
  label "priority:p0"           b60205 "Broken now. Drop other work"
  label "priority:p1"           d93f0b "Next, before any new feature"
  label "priority:p2"           fbca04 "Soon. Planned, not urgent"
  label "priority:p3"           fef2c0 "Someday. Keep it, do not plan it"

  # status
  label "status:needs-triage"   ededed "New. Nobody has set a priority yet"
  label "status:blocked"        000000 "Waiting on another issue or a decision"

  # resolution
  label "resolution:duplicate"  cfd3d7 "Closed. Another issue covers it"
  label "resolution:wontfix"    ffffff "Closed. It will not be done"

  # area (from AREA_LABELS_CSV)
  rest="${AREA_LABELS_CSV},"
  while [[ -n $rest ]]; do
    item="${rest%%,*}"
    rest="${rest#*,}"
    item="${item#"${item%%[![:space:]]*}"}"
    item="${item%"${item##*[![:space:]]}"}"
    [[ -n $item ]] || continue
    if [[ $item != area:* ]]; then
      item="area:$item"
    fi
    short_area="${item#area:}"
    [[ -n $short_area ]] || continue
    label "$item" 5319e7 "Area: $short_area"
  done

  # Fetch existing labels once into a variable so piping to `grep -q` never triggers
  # SIGPIPE under `set -o pipefail`.
  existing="$(gh label list --repo "$REPO" --limit 200 --json name --jq '.[].name')"

  for old in bug enhancement documentation "good first issue" "help wanted" invalid question duplicate wontfix; do
    grep -qxF "$old" <<<"$existing" || continue
    used="$(gh issue list --repo "$REPO" --label "$old" --state all --limit 1 --json number --jq 'length')"
    if (( used > 0 )); then
      printf 'keep %s: still used by an issue\n' "$old"
    else
      gh label delete "$old" --repo "$REPO" --yes
    fi
  done
}

main "$@"
