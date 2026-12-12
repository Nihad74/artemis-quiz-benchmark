#!/usr/bin/env python3
"""Track A attribution (decision D2): how much of the end-to-end change each refactor commit causes.

Usage:
    track_a_attribution.py --results DIR [--out FILE]

DIR contains one folder per commit (first 11 characters of the hash), as for track_a_compare.py. For every run that
exists on all commits, the report shows, per metric, the end-to-end change (relational baseline -> JSON candidate), the
change of each original commit pair (refactor commit against its parent), and the residual beyond those pairs.
The residual includes further refactoring commits (cbdedcfda13, e4e80d35b97; decision D2) as well as
unrelated changes; it is not all unrelated drift. A second table follows one run through every measured commit.

A pair counts only if both runs pass every check of track_a_compare.py (validity on both commits, same benchmark code,
database and dataset, same requests per step, same results). The script exits with status 1 if a pair or the end-to-end
comparison is not comparable or a run is missing on a commit.

Statement counts of the relational commits vary by a few percent between runs (hash-set order, decision D34), so a
pair difference of a few percent on statements can be noise; written rows repeat exactly.
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

import track_a_compare as compare

BASELINE, CANDIDATE = "43bafcee17c", "8325896e0b4"
# (parent, refactor commit, what it changes), in history order.
PAIRS = [
    ("43bafcee17c", "f3463b75408", "answers, questions and statistics as JSON"),
    ("6e7f91f2b3e", "907d2609899", "participation endpoints in OpenAPI"),
    ("c136826e299", "24a062759c2", "statistics on demand"),
    ("edffb105474", "cad98cdd8bf", "drop the old statistics tables"),
    ("a56c3380f27", "8d58858f353", "quiz endpoints in the generated API contract"),
]
CHAIN = [BASELINE, "f3463b75408", "6e7f91f2b3e", "907d2609899", "c136826e299", "24a062759c2", "edffb105474", "cad98cdd8bf", "a56c3380f27", "8d58858f353",
         CANDIDATE]
METRICS = [
    ("sync statements", lambda step: step["statements"]),
    ("async statements", lambda step: step["async_statements"]),
    ("combined rows", lambda step: step["rows"] + step["async_rows"]),
    ("combined joins", lambda step: step["joins"] + step["async_joins"]),
    ("gzip bytes", lambda step: step["gzip"]),
]
CHAIN_RUNS = [("mixed", 100, 10, 1), ("mixed", 10, 100, 1)]


def total(run: dict, metric) -> int:
    return sum(metric(step) for step in compare.per_step(run).values())


def comparable(old: dict, new: dict) -> list[str]:
    problems = [f"old: {problem}" for problem in compare.validity_problems(old)] + [f"new: {problem}" for problem in compare.validity_problems(new)]
    return problems + compare.pair_problems(old, new, compare.per_step(old), compare.per_step(new))


def signed(value: int) -> str:
    return f"{value:+d}"


def attribution(runs: dict[str, dict], key: tuple) -> tuple[list[str], list[str]]:
    lines = [f"## {compare.run_name(key)}", ""]
    problems = []
    comparisons = [("end to end", BASELINE, CANDIDATE)] + [(f"`{new}` {label}", old, new) for old, new, label in PAIRS]
    for label, old, new in comparisons:
        for problem in comparable(runs[old][key], runs[new][key]):
            problems.append(f"{compare.run_name(key)}, {old} -> {new}: {problem}")
    if problems:
        return lines + ["**Not comparable.**", "", *[f"- {problem}" for problem in problems], ""], problems
    header = "| Change | " + " | ".join(name for name, _ in METRICS) + " |"
    lines += [header, "|" + "---|" * (len(METRICS) + 1)]
    end_to_end = [total(runs[CANDIDATE][key], metric) - total(runs[BASELINE][key], metric) for _, metric in METRICS]
    base_values = [total(runs[BASELINE][key], metric) for _, metric in METRICS]
    lines.append(f"| **end to end** `{BASELINE}` → `{CANDIDATE}` | "
                 + " | ".join(f"**{signed(delta)}** ({compare.change(base, base + delta)})" for delta, base in zip(end_to_end, base_values)) + " |")
    pair_sum = [0] * len(METRICS)
    for old, new, label in PAIRS:
        deltas = [total(runs[new][key], metric) - total(runs[old][key], metric) for _, metric in METRICS]
        pair_sum = [a + b for a, b in zip(pair_sum, deltas)]
        lines.append(f"| `{old}` → `{new}` {label} | " + " | ".join(signed(delta) for delta in deltas) + " |")
    lines.append("| residual beyond original five pairs (includes refactoring fixes) | " + " | ".join(signed(e - p) for e, p in zip(end_to_end, pair_sum)) + " |")
    return lines + [""], problems


def chain(runs: dict[str, dict], key: tuple) -> list[str]:
    steps = list(compare.per_step(runs[BASELINE][key]))
    per_commit = {commit: compare.per_step(runs[commit][key]) for commit in CHAIN}
    lines = [f"## Step by step through the history: {compare.run_name(key)}", "",
             "Sync statements / combined rows per step on every measured commit, in history order. Pairs: "
             + ", ".join(f"`{old}` → `{new}`" for old, new, _ in PAIRS) + ".", "",
             "| Step | " + " | ".join(f"`{commit[:7]}`" for commit in CHAIN) + " |", "|" + "---|" * (len(CHAIN) + 1)]
    for step in steps:
        cells = []
        for commit in CHAIN:
            entry = per_commit[commit].get(step)
            cells.append("–" if entry is None else f"{entry['statements']} / {entry['rows'] + entry['async_rows']}")
        lines.append(f"| {step} | " + " | ".join(cells) + " |")
    return lines + [""]


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--results", required=True)
    parser.add_argument("--out")
    arguments = parser.parse_args()
    results = Path(arguments.results).expanduser()
    try:
        runs = {commit: compare.load(results / commit) for commit in CHAIN}
    except compare.DuplicateRunError as duplicate:
        sys.exit(f"not comparable: {duplicate}")
    problems = [f"no runs found for {commit}" for commit, commit_runs in runs.items() if not commit_runs]
    keys = set.intersection(*(set(commit_runs) for commit_runs in runs.values())) if not problems else set()
    for commit, commit_runs in runs.items():
        problems += [f"{compare.run_name(key)}: missing on {commit}" for key in sorted(set().union(*runs.values()) - set(commit_runs))]
    lines = ["# Track A attribution: commit pairs against the end-to-end change", "",
             "Totals over all steps of a run. Sync: request thread; async: caused on other threads; combined: both. "
             "Gzip: sum of the gzip response sizes. Relational statement counts vary by a few percent between runs (D34).", ""]
    lines += ["Scope: the original five pairs are measured here. By decision D2, every commit that changes the quiz JSON "
              "persistence counts as refactoring, except `fc9a89cd6e0`; `cbdedcfda13` and `e4e80d35b97` have no full matrix yet. "
              "The residual includes their effects and unrelated changes; it is not all unrelated drift.", ""]
    for key in sorted(keys):
        if key[3] != 1:
            continue
        section, section_problems = attribution(runs, key)
        lines += section
        problems += section_problems
    for key in CHAIN_RUNS:
        if key in keys:
            lines += chain(runs, key)
    text = "\n".join(lines) + "\n"
    if arguments.out:
        Path(arguments.out).expanduser().write_text(text)
        print(f"wrote {arguments.out}")
    else:
        print(text)
    if problems:
        sys.exit("not comparable:\n" + "\n".join(f"  {problem}" for problem in problems))


if __name__ == "__main__":
    main()
