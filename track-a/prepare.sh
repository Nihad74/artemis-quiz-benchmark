#!/usr/bin/env bash
# Creates the worktree of every Track A commit with the benchmark test and the commit adapter, on any host.
#
# Usage: prepare.sh <worktree-root> [<commit>...]
#   worktree-root  folder for one worktree per commit, <worktree-root>/<commit> (created if missing)
#   commit         a measured commit (11 characters, for example 43bafcee17c); default: all of them
#
# Every worktree gets the shared benchmark files of java/benchmark/ (byte-identical on all commits, so the runs record
# the same tool revision) and the adapter of its persistence model from java/adapters/. The candidate also gets the
# unit tests of the tool (java/tool-tests/). Commits that do not forward -Dartemis.benchmark to the test JVM yet get
# patches/test-gradle-benchmark-flag.patch. The change is one commit on a detached worktree of the measured commit, with a
# fixed author, committer, and date, so the worktree HEAD is the same on every host. The benchmark records the measured
# commit as the merge base with origin/develop.
#
# The worktrees belong to the Artemis clone ARTEMIS_REPO (default <worktree-root>/artemis), whose remote `origin` must be
# ls1intum/Artemis; if the folder does not exist, the script clones it without file contents and without a checkout
# (`--filter=blob:none --no-checkout`), and each worktree fetches the files it needs.
#
# It can run again: an existing worktree is reused if its HEAD is the measured commit plus the files of this folder and
# it has no uncommitted changes, else the script stops.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
benchmark_path="src/test/java/de/tum/cit/aet/artemis/quiz/benchmark"
fixture_path="src/test/java/de/tum/cit/aet/artemis/quiz/benchmarkfixture"
candidate="8325896e0b4"
all_commits=(43bafcee17c f3463b75408 6e7f91f2b3e 907d2609899 c136826e299 24a062759c2 edffb105474 cad98cdd8bf a56c3380f27 8d58858f353 "$candidate")

if (($# < 1)); then
    sed -n '3,6p' "$0" >&2
    exit 2
fi
mkdir -p "$1"
root="$(cd "$1" && pwd)"
shift
if (($# > 0)); then
    commits=("$@")
else
    commits=("${all_commits[@]}")
fi

git() { command git -C "$repo" "$@"; }
log() { printf '%s %s\n' "$(date -u +%H:%M:%S)" "$*"; }

# The adapter folder of <commit>: how the commit stores quiz answers and statistics.
adapter_of() {
    case "$1" in
    43bafcee17c) echo relational ;;                                         # relational answers, stored statistics
    f3463b75408 | 6e7f91f2b3e | 907d2609899 | c136826e299) echo stored-statistics ;; # JSON answers, stored JSON counters
    24a062759c2 | edffb105474 | cad98cdd8bf | a56c3380f27 | 8d58858f353 | "$candidate") echo on-demand ;; # statistics on demand
    *)
        echo "no adapter for $1; known commits: ${all_commits[*]}" >&2
        exit 1
        ;;
    esac
}

# Lines "<source file> <path in the worktree>" of everything this script adds to the worktree of <commit>.
files_of() {
    local commit="$1" file
    for file in "$here"/java/benchmark/*.java; do
        echo "$file $benchmark_path/$(basename "$file")"
    done
    echo "$here/java/adapters/$(adapter_of "$commit")/QuizBenchmarkAdapter.java $benchmark_path/QuizBenchmarkAdapter.java"
    if [[ "$commit" == "$candidate" ]]; then
        for file in "$here"/java/tool-tests/benchmark/*.java; do
            echo "$file $benchmark_path/$(basename "$file")"
        done
        echo "$here/java/tool-tests/benchmarkfixture/ScheduledJobFixture.java $fixture_path/ScheduledJobFixture.java"
    fi
}

# Whether the worktree <dir> holds exactly the files of this folder for <commit> at HEAD.
holds_files() {
    local dir="$1" commit="$2" source target
    while read -r source target; do
        command git -C "$dir" show "HEAD:$target" 2>/dev/null | cmp -s - "$source" || return 1
    done < <(files_of "$commit")
    command git -C "$dir" show HEAD:gradle/test.gradle | grep -q "artemis.benchmark"
}

for commit in "${commits[@]}"; do
    adapter_of "$commit" >/dev/null
done
repo="${ARTEMIS_REPO:-$root/artemis}"
if [[ ! -e "$repo" ]]; then
    log "cloning ls1intum/Artemis into $repo (without file contents)"
    command git clone --quiet --filter=blob:none --no-checkout https://github.com/ls1intum/Artemis.git "$repo"
fi
if [[ ! "$(git remote get-url origin)" =~ ls1intum/Artemis(\.git)?$ ]]; then
    echo "the remote origin of $repo is not ls1intum/Artemis: $(git remote get-url origin)" >&2
    exit 1
fi
log "fetching develop from origin"
git fetch --quiet --no-tags origin develop

for commit in "${commits[@]}"; do
    base="$(git rev-parse --verify --quiet "$commit^{commit}")" || {
        echo "$commit is not in develop of origin" >&2
        exit 1
    }
    dir="$root/$commit"

    if [[ -e "$dir" ]]; then
        if [[ "$(command git -C "$dir" rev-parse HEAD^ 2>/dev/null)" != "$base" ]] || ! holds_files "$dir" "$commit"; then
            echo "$dir exists but is not $commit with the files of $here; remove it (git worktree remove)" >&2
            exit 1
        fi
        log "$commit: worktree $dir exists"
    else
        git worktree add --quiet --detach "$dir" "$base"
        while read -r source target; do
            mkdir -p "$dir/$(dirname "$target")"
            cp "$source" "$dir/$target"
            command git -C "$dir" add "$target"
        done < <(files_of "$commit")
        if ! grep -q "artemis.benchmark" "$dir/gradle/test.gradle"; then
            command git -C "$dir" apply --index "$here/patches/test-gradle-benchmark-flag.patch"
        fi
        GIT_AUTHOR_NAME="Track A prepare.sh" GIT_AUTHOR_EMAIL="track-a@thesis.invalid" GIT_AUTHOR_DATE="2026-11-15T00:00:00Z" \
            GIT_COMMITTER_NAME="Track A prepare.sh" GIT_COMMITTER_EMAIL="track-a@thesis.invalid" GIT_COMMITTER_DATE="2026-11-15T00:00:00Z" \
            command git -C "$dir" -c core.hooksPath=/dev/null commit --quiet --no-gpg-sign \
            -m "Add the Track A quiz lifecycle benchmark ($(adapter_of "$commit") adapter)"
        log "$commit: worktree $dir at $(command git -C "$dir" rev-parse --short=11 HEAD) ($(adapter_of "$commit") adapter)"
    fi
    if [[ -n "$(command git -C "$dir" status --porcelain --untracked-files=no)" ]]; then
        echo "$dir has uncommitted changes" >&2
        exit 1
    fi
done
