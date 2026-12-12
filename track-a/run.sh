#!/usr/bin/env bash
# Runs the Track A quiz lifecycle benchmark in one worktree of prepare.sh and copies the run files to the results.
#
# Usage: run.sh <worktree> <results-root> [<runs>]
#   worktree      a worktree of prepare.sh, for example <worktree-root>/43bafcee17c
#   results-root  folder of all results; the run files go to <results-root>/<commit>/
#   runs          regular expression over the run names, for example mixed-s010-q010-r1 (default: all 15 runs)
#
# The test starts PostgreSQL with Testcontainers, so Docker must run. The worktree must have no uncommitted changes:
# the run files record the benchmark head, and the benchmark itself only checks its own sources. Existing run files of
# the commit in <results-root> are never overwritten; the comparison script rejects duplicate runs.
set -euo pipefail

if (($# < 2)); then
    sed -n '3,7p' "$0" >&2
    exit 2
fi
worktree="$(cd "$1" && pwd)"
mkdir -p "$2"
results="$(cd "$2" && pwd)"
runs="${3:-}"

if [[ -n "$(git -C "$worktree" status --porcelain --untracked-files=no)" ]]; then
    echo "$worktree has uncommitted changes" >&2
    exit 1
fi
commit="$(git -C "$worktree" merge-base HEAD origin/develop | cut -c1-11)"
output="$worktree/build/benchmark/track-a/$commit"
rm -rf "$output"

(
    cd "$worktree"
    if [[ -n "$runs" ]]; then
        export BENCHMARK_RUNS="$runs"
    fi
    ./gradlew test --tests "de.tum.cit.aet.artemis.quiz.benchmark.QuizLifecycleQueryBenchmarkTest" \
        -Dartemis.benchmark=true -x webapp --no-daemon --console=plain
)

shopt -s nullglob
files=("$output"/*.json)
if ((${#files[@]} == 0)); then
    echo "no run files in $output" >&2
    exit 1
fi
mkdir -p "$results/$commit"
for file in "${files[@]}"; do
    if [[ -e "$results/$commit/$(basename "$file")" ]]; then
        echo "$results/$commit/$(basename "$file") exists; move it away first" >&2
        exit 1
    fi
done
cp "${files[@]}" "$results/$commit/"
echo "copied ${#files[@]} run file(s) to $results/$commit"
