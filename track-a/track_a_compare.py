#!/usr/bin/env python3
"""Track A of the quiz module benchmark: compare the JSON files of two commits.

Usage:
    track_a_compare.py --results DIR --old COMMIT --new COMMIT [--out FILE]

DIR contains one folder per commit (the first 11 characters of the hash), each with the files that
QuizLifecycleQueryBenchmarkTest writes. A run is identified by question type, students, questions and repetition.

For every run the report shows, per step, the synchronous work (request thread), the asynchronous work the step
caused on other threads, and both combined; periodic jobs that happened to run during a window are listed apart and
are not part of any step. It also compares the plans of the statistics queries and the repetition of a run.

A run is compared only if it is valid on both commits and both commits did the same thing (decision D19):
- every measurement window closed with all background work finished, no row count is incomplete, and the statement
  count of the recorder equals the one of HibernateQueryInterceptor for every request;
- the row cross-check against the database matched, or the database offers none (reported as unavailable);
- both commits ran the same benchmark code (tool revision), on the same database product, with the same data;
- both commits received the same number of requests of every step;
- both commits produced the same questions, stored answers, scores and statistics, after the evaluation and after the
  re-evaluation;
- on PostgreSQL, the query plans cover every SELECT of the first request of every statistics step.
Runs that fail a check are listed with the reason, without numbers. A repeated run is compared with its first run only
if both are valid and used the same benchmark code, database product, and request counts. The script exits with
status 1 if a run is not comparable, if a repetition differs from its first run in one of these, if a run exists on one
commit only, if a results folder is empty, or if two files contain the same run.
"""

from __future__ import annotations

import argparse
import json
import sys
from collections import OrderedDict
from pathlib import Path

ROW_FIELDS = ("rowsInserted", "rowsUpdated", "rowsDeleted")
MAX_LISTED_DIFFERENCES = 10
EXPLAINED_STEP_PREFIX = "statistics-"


def run_key(run: dict) -> tuple[str, int, int, int]:
    return run["questionType"], run["students"], run.get("questionsPerQuiz", 0), run.get("repetition", 1)


def run_name(key: tuple[str, int, int, int]) -> str:
    kind, students, questions, repetition = key
    return f"{kind}, {students} students, {questions} questions" + (f", repetition {repetition}" if repetition != 1 else "")


class DuplicateRunError(ValueError):
    """Two result files describe the same run; loading one would silently hide the other."""


def load(directory: Path) -> dict[tuple[str, int, int, int], dict]:
    runs: dict[tuple[str, int, int, int], dict] = {}
    files: dict[tuple[str, int, int, int], Path] = {}
    for file in sorted(directory.glob("quiz-lifecycle-*.json")):
        data = json.loads(file.read_text())
        key = run_key(data)
        if key in files:
            raise DuplicateRunError(f"{files[key]} and {file} both contain the run {run_name(key)}; keep one of them")
        runs[key], files[key] = data, file
    return runs


def rows(summary: dict) -> int:
    return sum(summary[field] for field in ROW_FIELDS)


def per_step(run: dict) -> "OrderedDict[str, dict]":
    """Per step: totals over all requests of the step, synchronous (request thread) and asynchronous (caused on other threads)."""
    steps: OrderedDict[str, dict] = OrderedDict()
    for request in run["requests"]:
        totals = steps.setdefault(request["step"], {"requests": 0, "statements": 0, "statements_min": None, "statements_max": 0, "joins": 0, "rows": 0, "gzip": 0,
                                                    "async_statements": 0, "async_joins": 0, "async_rows": 0, "periodic_statements": 0})
        sql = request["requestThread"]
        totals["requests"] += 1
        totals["statements"] += sql["statements"]
        totals["statements_min"] = sql["statements"] if totals["statements_min"] is None else min(totals["statements_min"], sql["statements"])
        totals["statements_max"] = max(totals["statements_max"], sql["statements"])
        totals["joins"] += sql["joins"]
        totals["rows"] += rows(sql)
        totals["gzip"] += request["responseGzipBytes"]
        for other in request["otherThreads"].values():
            totals["async_statements"] += other["statements"]
            totals["async_joins"] += other["joins"]
            totals["async_rows"] += rows(other)
        for periodic in request.get("periodicJobs", {}).values():
            totals["periodic_statements"] += periodic["statements"]
    return steps


def change(old: float, new: float) -> str:
    if old == 0:
        return "n/a" if new == 0 else "new"
    return f"{(new - old) / old * 100:+.0f}%"


def validity_problems(run: dict) -> list[str]:
    """Reasons why the measurement of one run cannot be trusted."""
    problems = []
    unsettled = [f"{request['step']} (student {request['student']}): {', '.join(request.get('unsettledReasons') or ['unknown'])}" for request in run["requests"]
                 if not request["settled"]]
    if unsettled:
        problems.append(f"{len(unsettled)} window(s) closed with work in progress, first: {unsettled[0]}")
    incomplete = sum(1 for request in run["requests"]
                     if request["requestThread"]["rowCountsIncomplete"] or any(other["rowCountsIncomplete"] for other in request["otherThreads"].values()))
    if incomplete:
        problems.append(f"{incomplete} request(s) with incomplete row counts")
    mismatches = sum(1 for request in run["requests"]
                     if request.get("interceptorStatements") is not None and request["interceptorStatements"] != request["requestThread"]["statements"])
    if mismatches:
        problems.append(f"{mismatches} request(s) whose statement count differs from HibernateQueryInterceptor")
    counters = run["rowCounters"]
    if counters.get("available", counters["source"] != "unavailable") and not counters["matched"]:
        problems.append(f"row cross-check failed: JDBC {counters['jdbc']} vs database {counters['database']}")
    if "semantics" not in run:
        problems.append("no semantic fingerprint (recorded before decision D19 was implemented)")
    if run.get("excludedPools"):
        problems.append(f"pools excluded from the wait, so later tasks on them were not awaited: {', '.join(run['excludedPools'])}")
    problems += plan_coverage_problems(run)
    return problems


def workload_differences(first_steps: dict, second_steps: dict, first: str = "old", second: str = "new") -> list[str]:
    """Decision D19: both runs must receive the same number of requests of every step; otherwise the counts are not comparable."""
    differences = []
    for step in OrderedDict.fromkeys([*first_steps, *second_steps]):
        first_requests = first_steps[step]["requests"] if step in first_steps else 0
        second_requests = second_steps[step]["requests"] if step in second_steps else 0
        if first_requests != second_requests:
            differences.append(f"{step}: {first_requests} {first} vs {second_requests} {second} requests")
    return differences


SETUP_FIELDS = (("toolRevision", "benchmark code"), ("databaseProduct", "database product"), ("datasetFingerprint", "dataset"))
# The student logins carry the repetition, so that every run has its own users in the shared test database; the dataset fingerprint covers the answers
# per login and therefore differs between the repetitions of one configuration by design.
REPETITION_SETUP_FIELDS = tuple(entry for entry in SETUP_FIELDS if entry[0] != "datasetFingerprint")


def setup_differences(first_run: dict, second_run: dict, first: str = "old", second: str = "new", fields: tuple = SETUP_FIELDS) -> list[str]:
    """Both runs must use the same benchmark code and database product, and by default the same data."""
    differences = []
    for field, label in fields:
        first_value, second_value = first_run["environment"].get(field), second_run["environment"].get(field)
        if first_value != second_value:
            differences.append(f"different {label}: {first_value} {first} vs {second_value} {second}")
    return differences


def semantic_differences(old: object, new: object, path: str = "") -> list[str]:
    """Paths where the semantic fingerprints of the two commits differ."""
    if isinstance(old, dict) and isinstance(new, dict):
        differences = []
        for key in sorted(set(old) | set(new)):
            if key not in old or key not in new:
                differences.append(f"{path}/{key}: only on the {'new' if key not in old else 'old'} commit")
            else:
                differences += semantic_differences(old[key], new[key], f"{path}/{key}")
        return differences
    if isinstance(old, list) and isinstance(new, list):
        if len(old) != len(new):
            return [f"{path}: {len(old)} old vs {len(new)} new entries"]
        return [difference for index, (first, second) in enumerate(zip(old, new)) for difference in semantic_differences(first, second, f"{path}[{index}]")]
    return [] if old == new else [f"{path}: {old!r} old vs {new!r} new"]


def pair_problems(old: dict, new: dict, old_steps: dict, new_steps: dict) -> list[str]:
    """Reasons why two valid runs are not the same experiment."""
    problems = setup_differences(old, new)
    problems += workload_differences(old_steps, new_steps)
    if "semantics" in old and "semantics" in new:
        differences = semantic_differences(old["semantics"], new["semantics"])
        if differences:
            problems.append(f"different results (D19), {len(differences)} difference(s): " + "; ".join(differences[:MAX_LISTED_DIFFERENCES]))
    return problems


def step_table(old_steps: dict, new_steps: dict) -> list[str]:
    lines = ["| Step | Requests | Statements per request old / new (min–max) | Sync statements old → new | Async statements old → new | Combined statements old → new "
             "| Sync rows old → new | Async rows old → new | Combined rows old → new | Sync joins old → new | Async joins old → new | Combined joins old → new "
             "| Gzip bytes old → new |",
             "|---|---|---|---|---|---|---|---|---|---|---|---|---|"]

    def span(steps: dict) -> str:
        return f"{steps['statements_min']}–{steps['statements_max']}" if steps["statements_min"] != steps["statements_max"] else str(steps["statements_min"])

    for step, o in old_steps.items():
        n = new_steps[step]
        combined_old, combined_new = o["statements"] + o["async_statements"], n["statements"] + n["async_statements"]
        combined_rows_old, combined_rows_new = o["rows"] + o["async_rows"], n["rows"] + n["async_rows"]
        lines.append(f"| {step} | {o['requests']} | {span(o)} / {span(n)} | {o['statements']} → {n['statements']} ({change(o['statements'], n['statements'])}) "
                     f"| {o['async_statements']} → {n['async_statements']} | {combined_old} → {combined_new} ({change(combined_old, combined_new)}) "
                     f"| {o['rows']} → {n['rows']} ({change(o['rows'], n['rows'])}) | {o['async_rows']} → {n['async_rows']} "
                     f"| {combined_rows_old} → {combined_rows_new} ({change(combined_rows_old, combined_rows_new)}) | {o['joins']} → {n['joins']} "
                     f"| {o['async_joins']} → {n['async_joins']} | {o['joins'] + o['async_joins']} → {n['joins'] + n['async_joins']} "
                     f"| {o['gzip'] / o['requests']:.0f} → {n['gzip'] / n['requests']:.0f} |")
    fields = ("statements", "async_statements", "rows", "async_rows", "joins", "async_joins", "periodic_statements")
    total = {side: {field: sum(step[field] for step in steps.values()) for field in fields} for side, steps in (("old", old_steps), ("new", new_steps))}
    o, n = total["old"], total["new"]
    lines.append(f"| **all steps** | | | **{o['statements']} → {n['statements']} ({change(o['statements'], n['statements'])})** "
                 f"| {o['async_statements']} → {n['async_statements']} ({change(o['async_statements'], n['async_statements'])}) "
                 f"| **{o['statements'] + o['async_statements']} → {n['statements'] + n['async_statements']} "
                 f"({change(o['statements'] + o['async_statements'], n['statements'] + n['async_statements'])})** "
                 f"| **{o['rows']} → {n['rows']} ({change(o['rows'], n['rows'])})** | {o['async_rows']} → {n['async_rows']} ({change(o['async_rows'], n['async_rows'])}) "
                 f"| **{o['rows'] + o['async_rows']} → {n['rows'] + n['async_rows']} ({change(o['rows'] + o['async_rows'], n['rows'] + n['async_rows'])})** "
                 f"| {o['joins']} → {n['joins']} | {o['async_joins']} → {n['async_joins']} | {o['joins'] + o['async_joins']} → {n['joins'] + n['async_joins']} | |")
    lines.append("")
    lines.append(f"Periodic jobs during the windows (not part of any step): {o['periodic_statements']} → {n['periodic_statements']} statements.")
    return lines


def plan_summary(run: dict) -> "OrderedDict[str, dict]":
    """Decision D8: per statistics step, the sum of the plans of every SELECT the first request of the step executed."""
    steps: OrderedDict[str, dict] = OrderedDict()
    for plan in run.get("queryPlans", []):
        step = steps.setdefault(plan["step"], {"plans": 0, "rows": 0, "buffers": 0, "seq_scans": 0, "filtered": 0})
        step["plans"] += 1
        step["rows"] += plan["rows"]
        step["buffers"] += plan["sharedHitBlocks"] + plan["sharedReadBlocks"]
        step["seq_scans"] += sum(1 for scan in plan["scans"] if scan.startswith("Seq Scan"))
        step["filtered"] += sum(int(scan.split("removed by filter=")[1].split()[0]) for scan in plan["scans"])
    for name, step in steps.items():
        first = next(request for request in run["requests"] if request["step"] == name)
        step["selects"] = first["requestThread"]["selects"]
    return steps


def plan_coverage_problems(run: dict) -> list[str]:
    """On PostgreSQL the plans must cover the whole first request of every statistics step, also of a step without any plan; a plan per distinct SQL
    text alone would understate repeated queries. Other databases record no plans."""
    if run["environment"].get("databaseProduct") != "PostgreSQL":
        return []
    explained = plan_summary(run)
    problems = []
    for name in OrderedDict.fromkeys(request["step"] for request in run["requests"] if request["step"].startswith(EXPLAINED_STEP_PREFIX)):
        selects = next(request for request in run["requests"] if request["step"] == name)["requestThread"]["selects"]
        plans = explained[name]["plans"] if name in explained else 0
        if plans < selects:
            problems.append(f"query plans cover {plans} of the {selects} SELECTs of the first {name} request")
    return problems


def plan_table(old: dict, new: dict) -> list[str]:
    old_plans, new_plans = plan_summary(old), plan_summary(new)
    if not old_plans and not new_plans:
        return []
    lines = ["| Step | SELECTs explained old → new | Rows returned old → new | Buffers old → new | Sequential scans old → new | Rows removed by filters old → new |",
             "|---|---|---|---|---|---|"]
    empty = {"plans": 0, "rows": 0, "buffers": 0, "seq_scans": 0, "filtered": 0}
    for step in OrderedDict.fromkeys([*old_plans, *new_plans]):
        o, n = old_plans.get(step, empty), new_plans.get(step, empty)
        lines.append(f"| {step} | {o['plans']} → {n['plans']} | {o['rows']} → {n['rows']} | {o['buffers']} → {n['buffers']} | {o['seq_scans']} → {n['seq_scans']} "
                     f"| {o['filtered']} → {n['filtered']} |")
    return lines


def repeatability(runs: dict, commit: str) -> tuple[list[str], list[str]]:
    """Compares each repeated run with its first run on the same commit: written rows must repeat exactly; statements are reported. A repetition is shown
    without numbers if either run fails a validity check, or if the two runs used different benchmark code, database product, or request counts;
    the latter are also returned as problems, because the comparison of the commits does not see them."""
    lines, problems = [], []
    for key, run in sorted(runs.items()):
        if key[3] == 1 or (first := runs.get((*key[:3], 1))) is None:
            continue
        lines.append(f"- `{commit}` {run_name(key[:3] + (1,))}: repetition {key[3]} vs 1")
        invalid = [f"repetition {key[3]}: {problem}" for problem in validity_problems(run)] + [f"repetition 1: {problem}" for problem in validity_problems(first)]
        if invalid:
            lines += ["  - not shown, the measurement is not valid:", *[f"    - {problem}" for problem in invalid]]
            continue
        first_steps, repeat_steps = per_step(first), per_step(run)
        labels = ("repetition 1", f"repetition {key[3]}")
        different = setup_differences(first, run, *labels, REPETITION_SETUP_FIELDS) + workload_differences(first_steps, repeat_steps, *labels)
        if different:
            lines += ["  - not shown, the runs are not the same experiment:", *[f"    - {problem}" for problem in different]]
            problems += [f"`{commit}` {run_name(key)} vs repetition 1: {problem}" for problem in different]
            continue
        for step, repeat in repeat_steps.items():
            original = first_steps[step]
            same_rows = original["rows"] == repeat["rows"] and original["async_rows"] == repeat["async_rows"]
            lines.append(f"  - {step}: statements {original['statements']} vs {repeat['statements']} ({change(original['statements'], repeat['statements'])}), "
                         f"rows {'equal' if same_rows else 'DIFFERENT'} ({original['rows']}+{original['async_rows']} vs {repeat['rows']}+{repeat['async_rows']})")
    return lines, problems


def report(old_runs: dict, new_runs: dict, old_commit: str, new_commit: str) -> tuple[str, list[str]]:
    """Returns the report and the problems that make parts of it not comparable."""
    lines = [f"# Track A comparison: `{old_commit}` (old) vs `{new_commit}` (new)", "",
             "Sync: work on the request thread. Async: work the step caused on other threads (waited for until all background work finished). "
             "Combined: both. Totals are sums over all requests of a step. Gzip is the mean response size.", ""]
    problems = []
    for side, directory_runs, commit in (("old", old_runs, old_commit), ("new", new_runs, new_commit)):
        if not directory_runs:
            problems.append(f"no runs found for the {side} commit {commit}")
    only = [f"{run_name(key)}: only on the {side} commit"
            for side, keys in (("old", old_runs.keys() - new_runs.keys()), ("new", new_runs.keys() - old_runs.keys())) for key in sorted(keys)]
    problems += only
    if only:
        lines += ["## Runs without a counterpart (not compared)", "", *[f"- {problem}" for problem in only], ""]

    for key in sorted(old_runs.keys() & new_runs.keys()):
        old, new = old_runs[key], new_runs[key]
        old_steps, new_steps = per_step(old), per_step(new)
        lines += [f"## {run_name(key)}", ""]
        run_problems = [f"old: {problem}" for problem in validity_problems(old)] + [f"new: {problem}" for problem in validity_problems(new)]
        run_problems += pair_problems(old, new, old_steps, new_steps)
        if run_problems:
            problems += [f"{run_name(key)}: {problem}" for problem in run_problems]
            lines += ["**Not comparable.**", "", *[f"- {problem}" for problem in run_problems], ""]
            continue
        checks = []
        for side, run in (("old", old), ("new", new)):
            counters = run["rowCounters"]
            checks.append(f"{side} {'matched' if counters.get('available', True) else 'unavailable (no database counters)'}")
        lines += [f"Row cross-check: {', '.join(checks)}. Same questions, answers, scores and statistics on both commits (D19).", ""]
        lines += step_table(old_steps, new_steps)
        plans = plan_table(old, new)
        if plans:
            lines += ["", "Statistics query plans (EXPLAIN ANALYZE, D8): sums over every SELECT the first request of each step executed, repeated executions "
                          "included, each with the parameters it bound.", "", *plans]
        lines.append("")

    old_repeated, old_repeat_problems = repeatability(old_runs, old_commit)
    new_repeated, new_repeat_problems = repeatability(new_runs, new_commit)
    problems += old_repeat_problems + new_repeat_problems
    if old_repeated or new_repeated:
        lines += ["## Repeatability", "", "Each repeated run against the first run of the same configuration on the same commit.", "",
                  *old_repeated, *new_repeated, ""]
    return "\n".join(lines) + "\n", problems


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--results", required=True)
    parser.add_argument("--old", required=True)
    parser.add_argument("--new", required=True)
    parser.add_argument("--out")
    arguments = parser.parse_args()
    results = Path(arguments.results).expanduser()
    try:
        old_runs, new_runs = load(results / arguments.old[:11]), load(results / arguments.new[:11])
    except DuplicateRunError as duplicate:
        sys.exit(f"not comparable: {duplicate}")
    text, problems = report(old_runs, new_runs, arguments.old[:11], arguments.new[:11])
    if arguments.out:
        Path(arguments.out).expanduser().write_text(text)
        print(f"wrote {arguments.out}")
    else:
        print(text)
    if problems:
        sys.exit("not comparable:\n" + "\n".join(f"  {problem}" for problem in problems))


if __name__ == "__main__":
    main()
