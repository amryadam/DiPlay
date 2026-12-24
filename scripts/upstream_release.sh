#!/usr/bin/env bash
# Reports whether upstream has a release that this branch does not contain, and whether it merges cleanly.
# Prints a Markdown report whose first line is the tag, or nothing when this branch is up to date.
# Changes no branch and no file. Usage: scripts/upstream_release.sh [upstream tag]
set -euo pipefail
UPSTREAM=https://github.com/shihabal3amri/DiPlay.git

tag=${1:-$(git ls-remote --tags --refs "$UPSTREAM" 'v*' | sed 's#.*refs/tags/##' |
    grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' | sort -V | tail -n 1)}
git fetch --quiet --no-tags "$UPSTREAM" "refs/tags/$tag"
commit=$(git rev-parse 'FETCH_HEAD^{commit}')
if git merge-base --is-ancestor "$commit" HEAD; then exit 0; fi

echo "$tag"
echo
echo "Upstream released [$tag](https://github.com/shihabal3amri/DiPlay/releases/tag/$tag)," \
    "with $(git rev-list --count "HEAD..$commit") commits this branch does not have."
echo
if conflicts=$(git merge-tree --write-tree --name-only --no-messages HEAD "$commit"); then
    echo "It merges without conflicts. That says nothing about how it works in the car."
else
    echo "These files have conflicts:"
    echo
    # shellcheck disable=SC2016 # The backticks are Markdown, not a command.
    echo "$conflicts" | tail -n +2 | sed 's/.*/- `&`/'
fi
echo
echo "Follow the steps in \`MONJARO.md\`."
