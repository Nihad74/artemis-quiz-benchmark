# Artemis quiz benchmark

Benchmark tools of a bachelor's thesis about the quiz module of [Artemis](https://github.com/ls1intum/Artemis). The
thesis compares the relational persistence of quiz answers and statistics (`43bafcee17c`) with JSON persistence and
statistics calculated on demand (`8325896e0b4`). Track A counts database work, Track B measures runtime under load, and
Track C measures the API contract and the client integration code. Track C measures the candidate at `8d947604b7d`, which
completes the OpenAPI contract of the quiz module and changes no server behavior.

## Track A: database work

`track-a/` runs the life of one synchronized course quiz as a server integration test (MockMvc, PostgreSQL with
Testcontainers): create, update, start, students join, save, and submit, evaluation, statistics pages, and
re-evaluation. A recording wrapper below the connection pool counts every SQL statement, join, and written row the JDBC
driver reports, per request and per thread; PostgreSQL's table counters cross-check the rows, and `EXPLAIN ANALYZE`
replays every SELECT of the statistics pages. A run counts only if all background work finished and both commits
produce the same questions, answers, scores, and statistics. Each commit runs 15 runs: each question type with 1, 10,
and 100 students and 10 questions, a mixed quiz with 10 students and 1 or 100 questions, and a repetition.

| File | Purpose |
|---|---|
| `prepare.sh` | Clones Artemis, creates a worktree for each commit, and adds the benchmark files with the adapter of the commit. |
| `run.sh` | Runs the benchmark test in one worktree and copies the run files to the results. |
| `track_a_compare.py` | Writes a Markdown report of two commits; exits 1 if a run is invalid or the runs are not comparable. |
| `track_a_attribution.py` | Splits the end-to-end change into the five refactoring commit pairs and the rest. |
| `java/benchmark/` | The test and its tools, byte-identical on every commit. |
| `java/adapters/` | The only per-commit code, for the three persistence models: `relational` (`43bafcee17c`), `stored-statistics` (JSON answers with stored statistics, `f3463b75408` to `c136826e299`), and `on-demand` (from `24a062759c2` on). |
| `java/tool-tests/` | Unit tests of the tool; `prepare.sh` adds them to the candidate only. |
| `patches/` | Forwards `-Dartemis.benchmark` to the test JVM on commits that do not do this yet. |

Measured commits (each refactoring commit and its parent):

| Commit | Role | Commit | Role |
|---|---|---|---|
| `43bafcee17c` | relational baseline, parent of `f3463b75408` | `edffb105474` | parent of `cad98cdd8bf` |
| `f3463b75408` | answers, questions, and statistics as JSON | `cad98cdd8bf` | drops the old statistics tables |
| `6e7f91f2b3e` | parent of `907d2609899` | `a56c3380f27` | parent of `8d58858f353` |
| `907d2609899` | participation endpoints in OpenAPI | `8d58858f353` | quiz endpoints in the generated API contract |
| `c136826e299` | parent of `24a062759c2` | `8325896e0b4` | JSON candidate |
| `24a062759c2` | statistics on demand | | |

### Requirements

Docker, git, a JDK for Gradle, and Python 3. A full run of one commit takes about 21 minutes on an Apple M4 Pro.

### Usage

```bash
cd track-a
results=~/track-a-results

./prepare.sh ~/artemis-track-a
./run.sh ~/artemis-track-a/43bafcee17c "$results"
./run.sh ~/artemis-track-a/8325896e0b4 "$results"
python3 track_a_compare.py --results "$results" --old 43bafcee17c --new 8325896e0b4 --out "$results/comparison.md"
python3 track_a_attribution.py --results "$results" --out "$results/attribution.md"
```

`./run.sh <worktree> <results> mixed-s010-q010-r1` runs one run, for a pilot. The attribution needs the runs of all
eleven commits. The unit tests of the tool run in the candidate worktree with
`./gradlew test --tests "de.tum.cit.aet.artemis.quiz.benchmark.*Test" -x webapp`; the tests of the report scripts with
`python3 -m unittest discover -s track-a`.

## Track B: runtime benchmark

`track-b/` measures one synchronized live quiz under load with [k6](https://k6.io): students join, save, and submit
(Phase 1); after the evaluation, tutors open the statistics pages (Phase 2); then students practise at a fixed rate while
the tutors keep the statistics open, and `freshness.mjs` measures how fast the open pages show each practice result
(Phase 3). Before the quiz, the same students submit a text exercise (`control.js`): this control workflow touches no quiz
code, so a difference there is drift between the two Artemis versions. Both commits run in the same server image, on the
same seeded and migrated database, with fixed CPU sets and memory limits.

| Script | Purpose |
|---|---|
| `prepare.sh` | Clones Artemis, creates a worktree for each commit, applies the evaluation timer from `patches/`, and builds the server images (`build-image.sh`). |
| `check-host.sh` | Checks that the CPU sets and memory limits fit the Docker engine and records the host facts. |
| `migration-check.sh` | Seeds the baseline, migrates the database forward, and checks that the quiz results stay the same. Its output folder is the seed of the runs. |
| `run.sh` | Runs both sides in balanced order (A B, B A, ...), writes the raw files of each run, judges each run (`judge.mjs`), and writes `complete.json` when every side has enough valid runs. |
| `night.sh` | Runs one comparison at all scales overnight with frozen inputs (seed hashes, image ids, settings). |
| `report.py` | Writes a Markdown report from the run folders, including failed runs and the hypothesis checks. |
| `test/checks.sh` | Regression checks of run validity, completion, frozen inputs, and the freshness measurement, without a server. |

### Requirements

Docker with Compose v2, Bash 5 or later (macOS ships Bash 3.2; install it with Homebrew), git, Node 24, `jq`, `curl`, Python 3, and a JDK for Gradle. The default CPU
sets need 14 CPUs in the Docker engine; set `ARTEMIS_CPUSET`, `POSTGRES_CPUSET`, and `K6_CPUSET` on other hosts.

### Usage

```bash
cd track-b
results=~/track-b-results

./prepare.sh ~/artemis-track-b
./check-host.sh "$results/host.json"
EVALUATED_DURATION=300 ./migration-check.sh "$results/seed-2000" 2000 \
    artemis-thesis:43bafcee17c artemis-thesis:9.9.3 artemis-thesis:8325896e0b4
REPETITIONS=5 ./run.sh "$results/seed-2000" "$results/e2e-s2000" 2000 \
    artemis-thesis:43bafcee17c artemis-thesis:9.9.3,artemis-thesis:8325896e0b4
python3 report.py --out "$results/results.md" "$results/e2e-s2000"
```

Campaign runs verify the base commit label and start each server by its frozen image ID. Compose ignores ambient
`.env` files and `COMPOSE_*` variables. `night.sh` skips only matching campaign sets with five valid runs per side.
Incomplete requested scales return nonzero. Server failures stay separate as evidence (`failure.json`), never as
successful latency samples or completed sets. A failure suppresses retries only in the campaign that recorded it.
`NIGHT_CHECK=1 ./night.sh <comparison>` checks completion without starting a measurement.

H2 and H3 statistical verdicts require their specified pair, 2000 students, and five valid runs per side. H3 uses the
initial statistics reads after evaluation, with only five overview and five points observations per run.
The freshness verdict also requires captured practice POSTs at the specified 10/s rate (5% tolerance).
The freshness clock stops at the drain deadline. A valid capture of rejected POSTs remains server-failure evidence
even when it cannot produce a freshness result.

The judge checks every stored answer against the seeded selection. An unreadable evaluation log is a measurement
error, not evidence of failed evaluation. The report omits student result latency when no result arrived.

The usage line at the top of each script lists its parameters and environment variables.

## Track C: API contract and client integration code

`track-c/track_c.py` reads any Artemis commit without checking it out. It compares the quiz controller operations with
the committed OpenAPI specification (coverage) and counts the hand-written integration code in the quiz client
(`src/main/webapp/app/quiz`): HTTP calls, wire models, and mapping functions, with lines of code from `scc`. Hand-written
domain models are reported but not counted. `measure` writes one JSON file per commit; `report` writes `summary.md` and
`timeline.csv`. The default commits are the relational baseline, the candidate `8d947604b7d`, the commit pairs
`907d2609899`, `8d58858f353`, `96cacfdd43f`, and `8d947604b7d`, and with `--timeline` every `develop` commit between the
baseline and the candidate that touches the quiz client, the quiz controllers, or the specification.

### Requirements

An Artemis clone with `develop` fetched, git, Python 3 with PyYAML, and [`scc`](https://github.com/boyter/scc)
(`brew install scc`).

### Usage

The script measures the repository of the current folder:

```bash
cd ~/artemis    # a clone of ls1intum/Artemis
python3 ~/artemis-quiz-benchmark/track-c/track_c.py measure --out ~/track-c-results --timeline
python3 ~/artemis-quiz-benchmark/track-c/track_c.py report --out ~/track-c-results
```

`report` refuses measurements of another script version; run `measure --force` after a change of the script. The tests
run with `python3 -m unittest discover -s track-c`.

## Notes

- The credentials in `track-b/compose.yml` and `track-b/seed.mjs` are fixed values for a local test server. The server
  listens on `127.0.0.1` only. Do not use them anywhere else.
- `track-a/patches/` and `track-b/patches/` change Artemis source code, which is MIT licensed by TUM Applied Education
  Technologies. The Track A Java files are test code that runs inside Artemis.

## License

[MIT](LICENSE)
