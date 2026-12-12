"""Tests for track_a_compare.py.

Run from the repository root:
    python3 -m unittest discover -s thesis/benchmark -v
"""

from __future__ import annotations

import copy
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import track_a_compare  # noqa: E402

SCRIPT = Path(__file__).resolve().parent / "track_a_compare.py"


def sql(statements: int, joins: int = 0, inserted: int = 0, updated: int = 0, deleted: int = 0, incomplete: bool = False, selects: int | None = None) -> dict:
    return {"statements": statements, "selects": statements if selects is None else selects, "joins": joins, "rowsInserted": inserted, "rowsUpdated": updated,
            "rowsDeleted": deleted, "rowCountsIncomplete": incomplete}


def request(step: str, request_thread: dict, gzip: int = 0, other_threads: dict | None = None, periodic: dict | None = None, settled: bool = True,
            interceptor: int | None = None) -> dict:
    return {"step": step, "student": 0, "requestThread": request_thread, "responseGzipBytes": gzip, "otherThreads": other_threads or {}, "periodicJobs": periodic or {},
            "settled": settled, "unsettledReasons": [] if settled else ["taskScheduler: 1 running, 0 waiting"],
            "interceptorStatements": request_thread["statements"] if interceptor is None else interceptor}


def run(requests: list[dict], repetition: int = 1, matched: bool = True, available: bool = True, tool: str = "tool", database: str = "PostgreSQL",
        dataset: str = "data", scores: dict | None = None, plans: list | None = None, excluded: list | None = None) -> dict:
    return {"questionType": "mixed", "students": 2, "questionsPerQuiz": 10, "repetition": repetition,
            "environment": {"toolRevision": tool, "databaseProduct": database, "datasetFingerprint": dataset},
            "rowCounters": {"source": "pg_stat_user_tables" if available else "unavailable", "available": available, "matched": matched and available,
                            "jdbc": {"inserted": 1}, "database": {"inserted": 1 if matched else 2} if available else None},
            "semantics": {"afterEvaluation": {"scores": scores or {"qbstudent1": {"ratedResultScore": 50.0}}}},
            "queryPlans": plans or [], "excludedPools": excluded or [], "requests": requests}


def old_requests() -> list[dict]:
    return [
        request("create", sql(10, joins=1, inserted=5), gzip=400),
        request("save", sql(20, joins=4, inserted=3, updated=1), gzip=100, other_threads={"pool / Service.update": sql(2, joins=3, updated=2)},
                periodic={"taskScheduler / Cron.run": sql(7, updated=9)}),
        request("save", sql(30, joins=6, inserted=3, deleted=2), gzip=300),
        request("re-evaluate", sql(5), gzip=0),
    ]


def new_requests() -> list[dict]:
    return [
        request("create", sql(5, inserted=1), gzip=200),
        request("save", sql(10, joins=2, updated=4), gzip=50),
        request("save", sql(10, joins=2, updated=4), gzip=70),
        request("re-evaluate", sql(2), gzip=10, other_threads={"taskScheduler / Scores.run": sql(3, joins=2, updated=1)}),
    ]


def keyed(*runs: dict) -> dict:
    return {track_a_compare.run_key(entry): entry for entry in runs}


class PerStepTest(unittest.TestCase):

    def test_sync_async_and_periodic_work_are_kept_apart(self):
        steps = track_a_compare.per_step(run(old_requests()))
        self.assertEqual(list(steps), ["create", "save", "re-evaluate"])
        save = steps["save"]
        self.assertEqual((save["requests"], save["statements"], save["statements_min"], save["statements_max"]), (2, 50, 20, 30))
        self.assertEqual((save["rows"], save["async_statements"], save["async_rows"], save["periodic_statements"]), (9, 2, 2, 7))


class ChangeTest(unittest.TestCase):

    def test_relative_change(self):
        self.assertEqual(track_a_compare.change(200, 50), "-75%")
        self.assertEqual(track_a_compare.change(204, 1115), "+447%")
        self.assertEqual(track_a_compare.change(0, 0), "n/a")
        self.assertEqual(track_a_compare.change(0, 3), "new")


class ReportTest(unittest.TestCase):

    def compare(self, old_runs: list[dict], new_runs: list[dict]) -> tuple[list[str], list[str]]:
        text, problems = track_a_compare.report(keyed(*old_runs), keyed(*new_runs), "aaaaaaaaaaa", "bbbbbbbbbbb")
        return text.splitlines(), problems

    @staticmethod
    def row(lines: list[str], step: str) -> str:
        return next(line for line in lines if line.startswith(f"| {step} "))

    def assert_not_comparable(self, old: dict, new: dict, reason: str):
        lines, problems = self.compare([old], [new])
        self.assertTrue(any(reason in problem for problem in problems), problems)
        self.assertIn("**Not comparable.**", lines)
        self.assertFalse([line for line in lines if line.startswith("| ")], "no numbers for a run that is not comparable")

    def test_valid_equal_runs_report_synchronous_asynchronous_and_combined_work(self):
        lines, problems = self.compare([run(old_requests())], [run(new_requests())])
        self.assertEqual(problems, [])
        self.assertIn("## mixed, 2 students, 10 questions", lines)
        self.assertIn("Row cross-check: old matched, new matched. Same questions, answers, scores and statistics on both commits (D19).", lines)
        self.assertEqual(self.row(lines, "save"), "| save | 2 | 20–30 / 10 | 50 → 20 (-60%) | 2 → 0 | 52 → 20 (-62%) | 9 → 8 (-11%) | 2 → 0 | 11 → 8 (-27%) "
                                                  "| 10 → 4 | 3 → 0 | 13 → 4 | 200 → 60 |")
        self.assertEqual(self.row(lines, "re-evaluate"), "| re-evaluate | 1 | 5 / 2 | 5 → 2 (-60%) | 0 → 3 | 5 → 5 (+0%) | 0 → 0 (n/a) | 0 → 1 | 0 → 1 (new) "
                                                         "| 0 → 0 | 0 → 2 | 0 → 2 | 0 → 10 |")
        self.assertEqual(self.row(lines, "**all steps**"), "| **all steps** | | | **65 → 27 (-58%)** | 2 → 3 (+50%) | **67 → 30 (-55%)** | **14 → 9 (-36%)** "
                                                           "| 2 → 1 (-50%) | **16 → 10 (-38%)** | 11 → 4 | 3 → 2 | 14 → 6 | |")
        self.assertIn("Periodic jobs during the windows (not part of any step): 7 → 0 statements.", lines)

    def test_unavailable_cross_check_is_named_and_does_not_block(self):
        lines, problems = self.compare([run(old_requests(), available=False)], [run(new_requests())])
        self.assertEqual(problems, [])
        self.assertIn("Row cross-check: old unavailable (no database counters), new matched. Same questions, answers, scores and statistics on both commits (D19).",
                      lines)

    def test_invalid_measurements_are_not_compared(self):
        unsettled = old_requests()
        unsettled[1] = request("save", sql(20), settled=False)
        incomplete = old_requests()
        incomplete[1] = request("save", sql(20, incomplete=True))
        mismatch = old_requests()
        mismatch[1] = request("save", sql(20), interceptor=21)
        cases = {
            "window(s) closed with work in progress": run(unsettled),
            "incomplete row counts": run(incomplete),
            "differs from HibernateQueryInterceptor": run(mismatch),
            "row cross-check failed": run(old_requests(), matched=False),
        }
        for reason, old in cases.items():
            with self.subTest(reason=reason):
                self.assert_not_comparable(old, run(new_requests()), reason)
        without_semantics = run(old_requests())
        del without_semantics["semantics"]
        self.assert_not_comparable(without_semantics, run(new_requests()), "no semantic fingerprint")
        self.assert_not_comparable(run(old_requests(), excluded=["artemis-task"]), run(new_requests()), "pools excluded from the wait")

    def test_different_experiments_are_not_compared(self):
        self.assert_not_comparable(run(old_requests(), tool="a"), run(new_requests(), tool="b"), "different benchmark code")
        self.assert_not_comparable(run(old_requests(), database="MySQL"), run(new_requests()), "different database product")
        self.assert_not_comparable(run(old_requests(), dataset="x"), run(new_requests()), "different dataset")

    def test_different_results_are_not_compared(self):
        self.assert_not_comparable(run(old_requests()), run(new_requests(), scores={"qbstudent1": {"ratedResultScore": 40.0}}),
                                   "/afterEvaluation/scores/qbstudent1/ratedResultScore: 50.0 old vs 40.0 new")

    def test_unequal_request_counts_are_not_compared(self):
        self.assert_not_comparable(run(old_requests()), run(new_requests()[:3]), "re-evaluate: 1 old vs 0 new requests")

    def test_runs_without_a_counterpart_and_empty_folders_are_reported(self):
        lines, problems = self.compare([run(old_requests()), run(old_requests(), repetition=2)], [run(new_requests())])
        self.assertIn("mixed, 2 students, 10 questions, repetition 2: only on the old commit", problems)
        self.assertIn("## Runs without a counterpart (not compared)", lines)
        _, problems = self.compare([], [run(new_requests())])
        self.assertIn("no runs found for the old commit aaaaaaaaaaa", problems)

    def test_repeatability_compares_a_repeated_run_with_the_first_one(self):
        repeat = run(copy.deepcopy(old_requests()), repetition=2, dataset="logins of repetition 2")
        repeat["requests"][0]["requestThread"]["statements"] = 12
        repeat["requests"][0]["interceptorStatements"] = 12
        repeat["requests"][2]["requestThread"]["rowsDeleted"] = 3
        lines, problems = self.compare([run(old_requests()), repeat], [run(new_requests()), run(new_requests(), repetition=2, dataset="logins of repetition 2")])
        self.assertEqual(problems, [], "the logins, and so the dataset fingerprint, differ between repetitions by design")
        self.assertIn("  - create: statements 10 vs 12 (+20%), rows equal (5+0 vs 5+0)", lines)
        self.assertIn("  - save: statements 50 vs 50 (+0%), rows DIFFERENT (9+2 vs 10+2)", lines)

    def test_an_invalid_repetition_is_named_without_numbers(self):
        unsettled = old_requests()
        unsettled[0] = request("create", sql(99, inserted=5), settled=False)
        lines, problems = self.compare([run(old_requests()), run(unsettled, repetition=2)], [run(new_requests()), run(new_requests(), repetition=2)])
        section = lines[lines.index("## Repeatability"):]
        old_block = section[next(i for i, line in enumerate(section) if line.startswith("- `aaaaaaaaaaa`")):next(i for i, line in enumerate(section) if line.startswith("- `bbbbbbbbbbb`"))]
        self.assertEqual(old_block, ["- `aaaaaaaaaaa` mixed, 2 students, 10 questions: repetition 2 vs 1", "  - not shown, the measurement is not valid:",
                                     "    - repetition 2: 1 window(s) closed with work in progress, first: create (student 0): taskScheduler: 1 running, 0 waiting"])
        self.assertIn("  - create: statements 5 vs 5 (+0%), rows equal (1+0 vs 1+0)", section, "the valid repetition of the other commit is still shown")
        self.assertTrue(any("repetition 2" in problem for problem in problems))

    def test_query_plans_cover_every_select_of_the_first_request(self):
        plans = [{"step": "statistics-points", "rows": 10, "sharedHitBlocks": 5, "sharedReadBlocks": 1,
                  "scans": ["Seq Scan on result: rows=10 removed by filter=90 loops=1", "Index Scan on jhi_user: rows=10 removed by filter=0 loops=10"]}]
        without_selects = [*old_requests(), request("statistics-points", sql(1, selects=0))]
        lines, problems = self.compare([run(without_selects)], [run([*new_requests(), request("statistics-points", sql(1))], plans=plans)])
        self.assertEqual(problems, [])
        self.assertIn("| statistics-points | 0 → 1 | 0 → 10 | 0 → 6 | 0 → 1 | 0 → 90 |", lines)
        self.assert_not_comparable(run(without_selects), run([*new_requests(), request("statistics-points", sql(3))], plans=plans),
                                   "query plans cover 1 of the 3 SELECTs of the first statistics-points request")

    def test_a_statistics_step_without_any_plan_is_not_compared(self):
        plans = [{"step": "statistics-points", "rows": 1, "sharedHitBlocks": 1, "sharedReadBlocks": 0, "scans": []}]
        new = run([*new_requests(), request("statistics-points", sql(1)), request("statistics-overview", sql(1))], plans=plans)
        self.assert_not_comparable(run([*old_requests(), request("statistics-points", sql(1)), request("statistics-overview", sql(1))], plans=plans), new,
                                   "old: query plans cover 0 of the 1 SELECTs of the first statistics-overview request")

    def test_other_databases_need_no_plans(self):
        _, problems = self.compare([run([*old_requests(), request("statistics-points", sql(2))], database="MySQL")],
                                   [run([*new_requests(), request("statistics-points", sql(1))], database="MySQL")])
        self.assertEqual(problems, [])

    def repetition_section(self, old_runs: list[dict], new_runs: list[dict]) -> tuple[list[str], list[str]]:
        lines, problems = self.compare(old_runs, new_runs)
        return lines[lines.index("## Repeatability"):], problems

    def test_a_repetition_with_other_benchmark_code_is_not_compared_with_the_first_run(self):
        section, problems = self.repetition_section([run(old_requests()), run(old_requests(), repetition=2, tool="other")],
                                                    [run(new_requests()), run(new_requests(), repetition=2, tool="other")])
        self.assertIn("  - not shown, the runs are not the same experiment:", section)
        self.assertIn("    - different benchmark code: tool repetition 1 vs other repetition 2", section)
        self.assertFalse(any("statements" in line for line in section), section)
        self.assertIn("`aaaaaaaaaaa` mixed, 2 students, 10 questions, repetition 2 vs repetition 1: different benchmark code: tool repetition 1 vs other repetition 2",
                      problems)
        self.assertIn("`bbbbbbbbbbb` mixed, 2 students, 10 questions, repetition 2 vs repetition 1: different benchmark code: tool repetition 1 vs other repetition 2",
                      problems)

    def test_a_repetition_with_another_database_or_workload_is_not_compared_with_the_first_run(self):
        _, problems = self.repetition_section([run(old_requests()), run(old_requests(), repetition=2, database="MySQL")],
                                              [run(new_requests()), run(new_requests(), repetition=2, database="MySQL")])
        self.assertTrue(any(problem.endswith("different database product: PostgreSQL repetition 1 vs MySQL repetition 2") for problem in problems), problems)
        shorter_old = [entry for entry in old_requests() if entry["step"] != "re-evaluate"]
        shorter_new = [entry for entry in new_requests() if entry["step"] != "re-evaluate"]
        section, problems = self.repetition_section([run(old_requests()), run(shorter_old, repetition=2)], [run(new_requests()), run(shorter_new, repetition=2)])
        self.assertIn("    - re-evaluate: 1 repetition 1 vs 0 repetition 2 requests", section)
        self.assertTrue(any(problem.endswith("re-evaluate: 1 repetition 1 vs 0 repetition 2 requests") for problem in problems), problems)

    def test_duplicate_result_files_are_rejected_and_named(self):
        with tempfile.TemporaryDirectory() as directory:
            for name in ("quiz-lifecycle-mixed-s002-q010.json", "quiz-lifecycle-mixed-s002-q010-copy.json"):
                (Path(directory) / name).write_text(json.dumps(run(old_requests())))
            with self.assertRaises(track_a_compare.DuplicateRunError) as duplicate:
                track_a_compare.load(Path(directory))
            self.assertIn("quiz-lifecycle-mixed-s002-q010-copy.json", str(duplicate.exception))
            self.assertIn("quiz-lifecycle-mixed-s002-q010.json", str(duplicate.exception))


class CommandTest(unittest.TestCase):

    def run_script(self, old: dict | None, new: dict) -> subprocess.CompletedProcess:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        root = Path(directory.name)
        for commit, data in (("aaaaaaaaaaa", old), ("bbbbbbbbbbb", new)):
            (root / commit).mkdir()
            if data is not None:
                (root / commit / "quiz-lifecycle-mixed-s002-q010.json").write_text(json.dumps(data))
        self.out = root / "comparison.md"
        return subprocess.run([sys.executable, str(SCRIPT), "--results", str(root), "--old", "aaaaaaaaaaa", "--new", "bbbbbbbbbbb", "--out", str(self.out)],
                              capture_output=True, text=True)

    def test_exit_status_is_zero_for_comparable_runs(self):
        result = self.run_script(run(old_requests()), run(new_requests()))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("| **all steps** |", self.out.read_text())

    def test_exit_status_is_one_for_unequal_workloads(self):
        result = self.run_script(run(old_requests()), run(new_requests()[:3]))
        self.assertEqual(result.returncode, 1)
        self.assertIn("re-evaluate: 1 old vs 0 new requests", result.stderr)
        self.assertIn("Not comparable", self.out.read_text())

    def test_exit_status_is_one_for_an_empty_results_folder(self):
        result = self.run_script(None, run(new_requests()))
        self.assertEqual(result.returncode, 1)
        self.assertIn("no runs found for the old commit", result.stderr)


if __name__ == "__main__":
    unittest.main()
