"""Tests for track_c.py.

Run from the repository root:
    python3 -m unittest discover -s thesis/benchmark -v

The end-to-end tests build a small git repository with known controllers, an OpenAPI specification, and client files,
and check the exact metrics that measure_commit reports for it. They need git and scc.
"""

from __future__ import annotations

import argparse
import json
import shutil
import subprocess
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import track_c  # noqa: E402


class PathMatchingTest(unittest.TestCase):

    def test_normalize_path_ignores_parameter_names_and_slashes(self):
        self.assertEqual(track_c.normalize_path("api/quiz//quiz-exercises/{quizExerciseId}/"), "/api/quiz/quiz-exercises/{}")
        self.assertEqual(track_c.normalize_path("/api/quiz/quiz-exercises/{id}"), track_c.normalize_path("api/quiz/quiz-exercises/{exerciseId}"))

    def test_single_star_matches_one_segment_only(self):
        regex = track_c.ant_pattern_to_regex("/api/quiz/quiz-exercises/*/start-batch")
        self.assertTrue(regex.match("/api/quiz/quiz-exercises/{}/start-batch"))
        self.assertFalse(regex.match("/api/quiz/quiz-exercises/{}/batches/{}/start-batch"))
        self.assertFalse(regex.match("/api/quiz/quiz-exercises/{}/start-batch/extra"))

    def test_double_star_matches_several_segments(self):
        regex = track_c.ant_pattern_to_regex("/api/tutorialgroup/courses/*/tutorial-groups-configuration/**")
        self.assertTrue(regex.match("/api/tutorialgroup/courses/{}/tutorial-groups-configuration/{}/x"))
        self.assertFalse(regex.match("/api/tutorialgroup/courses/{}/other/{}"))

    def test_pattern_characters_are_literal(self):
        self.assertFalse(track_c.ant_pattern_to_regex("/api/a.b").match("/api/aXb"))


class JavaParsingTest(unittest.TestCase):

    def test_comments_are_removed_but_strings_are_kept(self):
        source = textwrap.dedent('''\
            // @GetMapping("line")
            /* @GetMapping("block") */
            String a = "http://example.com/*not a comment*/";
            String b = "escaped \\" // still a string";
            char c = '"';
            String d = """
                text block // kept
                """;
            @GetMapping("kept")
            ''')
        stripped = track_c.strip_java_comments(source)
        self.assertNotIn('"line"', stripped)
        self.assertNotIn('"block"', stripped)
        self.assertIn('"http://example.com/*not a comment*/"', stripped)
        self.assertIn('// still a string', stripped)
        self.assertIn("text block // kept", stripped)
        self.assertIn('@GetMapping("kept")', stripped)

    def test_mapping_arguments_forms(self):
        cases = {
            '"quiz-exercises/{id}"': (["quiz-exercises/{id}"], [], []),
            'value = "a", consumes = MediaType.MULTIPART_FORM_DATA_VALUE': (["a"], [], []),
            '{ "a", "b" }': (["a", "b"], [], []),
            'path = "a", method = { RequestMethod.GET, RequestMethod.HEAD }': (["a"], ["GET", "HEAD"], []),
            "QUIZ_PATH": ([], [], ["QUIZ_PATH"]),
        }
        for arguments, (paths, methods, unresolved) in cases.items():
            with self.subTest(arguments=arguments):
                parsed = track_c.parse_mapping_arguments(arguments)
                self.assertEqual((parsed.paths, parsed.methods, parsed.unresolved), (paths, methods, unresolved))

    def test_method_name_skips_throws_clause(self):
        header = "\n    @PutMapping(\"x\")\n    public ResponseEntity<Void> update(@PathVariable long id, @RequestPart(\"e\") String e) throws IOException, URISyntaxException "
        self.assertEqual(track_c.method_name(header), "update")


class ClientParsingTest(unittest.TestCase):

    def test_url_from_field_template_and_local_variable(self):
        source = textwrap.dedent("""\
            export class S {
                private resourceUrl = 'api/quiz/quiz-exercises';
                a(id: number) {
                    return this.http.get(`${this.resourceUrl}/${id}/statistics`);
                }
                b(id: number) {
                    const url = `api/quiz/exercises/${id}/submissions/live`;
                    return this.http.post(url, {});
                }
            }
            """)
        fields = track_c.string_fields(source)
        first = source.index("this.http.get")
        second = source.index("this.http.post")
        self.assertEqual(track_c.resolve_url(source, first, "`${this.resourceUrl}/${id}/statistics`", fields), "api/quiz/quiz-exercises/{}/statistics")
        self.assertEqual(track_c.resolve_url(source, second, "url", fields), "api/quiz/exercises/{}/submissions/live")

    def test_call_target(self):
        quiz_suffixes = {"/quiz-exercises/{}/legacy"}
        self.assertEqual(track_c.call_target("api/quiz/anything", quiz_suffixes), "quiz")
        self.assertEqual(track_c.call_target("api/core/quiz-exercises/{}/legacy", quiz_suffixes), "quiz")
        self.assertEqual(track_c.call_target("api/core/courses", quiz_suffixes), "other")
        self.assertEqual(track_c.call_target("", quiz_suffixes), "unknown")

    def test_code_lines_skips_blank_and_comment_lines(self):
        text = "a();\n\n// x\n/*\n * y\n */\n/** z */\nb();\n"
        self.assertEqual(track_c.code_lines(text), 2)


# ---------------------------------------------------------------------------------------------------------------------
# End to end: measure_commit on a small repository with known content.

CONTROLLER = "src/main/java/de/tum/cit/aet/artemis/quiz/web"
CLIENT = "src/main/webapp/app/quiz"

FIXTURE_FILES = {
    f"{CONTROLLER}/QuizResource.java": """\
        package de.tum.cit.aet.artemis.quiz.web;

        /**
         * Javadoc that mentions @GetMapping("javadoc") must not count.
         */
        @RestController
        @RequestMapping("api/quiz/")
        public class QuizResource {

            // @DeleteMapping("commented-out")

            @GetMapping("quiz-exercises/{quizExerciseId}")
            public ResponseEntity<String> getQuiz(@PathVariable long quizExerciseId) {
                String url = "http://example.com/x";
                return null;
            }

            @PutMapping(value = "quiz-exercises/{id}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
            public ResponseEntity<Void> updateQuiz(@PathVariable long id, @RequestPart("exercise") String body) throws IOException {
                return null;
            }

            @PostMapping({ "quiz-exercises/{id}/start-batch", "quiz-exercises/{id}/join" })
            public void joinBatch(@PathVariable long id) {
            }

            @RequestMapping(value = "quiz-exercises/{id}/legacy", method = { RequestMethod.GET, RequestMethod.HEAD })
            public void legacy(@PathVariable long id) {
            }

            @Hidden
            @DeleteMapping("quiz-exercises/{id}")
            public void deleteQuiz(@PathVariable long id) {
            }

            @GetMapping(QUIZ_PATH)
            public void constantPath() {
            }
        }
        """,
    f"{CONTROLLER}/admin/QuizAdminResource.java": """\
        package de.tum.cit.aet.artemis.quiz.web.admin;

        @RestController
        @RequestMapping("api/quiz/")
        public class QuizAdminResource {

            @GetMapping("admin/stats")
            public void stats() {
            }

            @GetMapping("quiz-exercises/{exerciseId}")
            public void alias(@PathVariable long exerciseId) {
            }
        }
        """,
    f"{CONTROLLER}/QuizWebUtil.java": """\
        package de.tum.cit.aet.artemis.quiz.web;

        public class QuizWebUtil {

            @GetMapping("not-a-controller")
            public void ignored() {
            }
        }
        """,
    "config/openapi/openapi.yaml": """\
        openapi: 3.0.1
        paths:
          /api/quiz/quiz-exercises/{quizExerciseId}:
            parameters:
              - name: quizExerciseId
            get:
              responses:
                '200':
                  content:
                    application/json:
                      schema: {$ref: '#/components/schemas/QuizDetails'}
            put: {}
          /api/quiz/quiz-exercises/{id}/join:
            post: {}
          /api/quiz/admin/stats:
            get: {}
          /api/quiz/quiz-exercises/{id}/removed:
            get: {}
          /api/core/courses:
            get: {}
          /api/hyperion/generate:
            post:
              requestBody:
                content:
                  application/json:
                    schema: {$ref: '#/components/schemas/GenerationRequest'}
        components:
          schemas:
            QuizDetails:
              properties:
                questions: {type: array, items: {$ref: '#/components/schemas/QuizQuestionDetails'}}
            QuizQuestionDetails: {type: object}
            GenerationRequest: {type: object}
        """,
    "gradle/openapi.gradle": """\
        args = [
            "-Dspringdoc.packages-to-scan=de.tum.cit.aet.artemis.core.web,de.tum.cit.aet.artemis.quiz.web",
            "-Dspringdoc.paths-to-exclude=/api/quiz/quiz-exercises/*/start-batch,/api/other/**",
        ]
        """,
    # HTTP code: three manual quiz calls (3 + 4 + 3 code lines), one call to another module, one helper method.
    f"{CLIENT}/manage/quiz.service.ts": """\
        import { HttpClient } from '@angular/common/http';
        import { inject } from '@angular/core';
        import { Observable } from 'rxjs';
        import { QuizView } from 'app/quiz/shared/quiz-view.model';
        import { QuizSubmissionDTO } from 'app/quiz/shared/quiz-submission.dto';
        import { QuizDetails } from 'app/openapi/model/quiz-details';

        export class QuizService {
            private http = inject(HttpClient);
            private resourceUrl = 'api/quiz/quiz-exercises';

            helper(): number {
                const a = 1;
                return a;
            }

            find(id: number): Observable<QuizView> {
                return this.http.get<QuizView>(`${this.resourceUrl}/${id}`);
            }

            submit(id: number, submission: QuizSubmissionDTO): Observable<void> {
                const url = `api/quiz/exercises/${id}/submissions/live`;
                return this.http.post<void>(url, submission);
            }

            legacy(id: number): Observable<void> {
                return this.http.request<void>('GET', `api/core/quiz-exercises/${id}/legacy`);
            }

            courses(): Observable<void> {
                return this.http.get<void>('api/core/courses');
            }
        }
        """,
    # Uses the generated client only: not manual integration code.
    f"{CLIENT}/manage/quiz-api.service.ts": """\
        import { QuizApi } from 'app/openapi/api/quiz-api';
        import { QuizDetails } from 'app/openapi/model/quiz-details';
        export class QuizApiService {
            constructor(private api: QuizApi) {}
        }
        """,
    # Wire models: QuizView is a response type; its property type, its parent, the subclass of the property type, and the property type of that
    # subclass are serialized with it (8 + 3 + 5 + 5 + 3 code lines).
    f"{CLIENT}/shared/quiz-view.model.ts": """\
        import { BaseView } from 'app/quiz/shared/base-view.model';
        import { QuestionView } from 'app/quiz/shared/question-view.model';

        export interface QuizView extends BaseView {
            id: number;
            // comment
            title: string;

            questions?: QuestionView[];
            load(): void;
        }
        """,
    f"{CLIENT}/shared/base-view.model.ts": """\
        export abstract class BaseView {
            created?: string;
        }
        """,
    f"{CLIENT}/shared/question-view.model.ts": """\
        import { Registry } from 'app/quiz/shared/registry.model';
        export class QuestionView {
            text?: string;
            static registry: Registry;
        }
        """,
    f"{CLIENT}/shared/choice-question-view.model.ts": """\
        import { QuestionView } from 'app/quiz/shared/question-view.model';
        import { OptionView } from 'app/quiz/shared/option-view.model';
        export class ChoiceQuestionView extends QuestionView {
            options: OptionView[] = [];
        }
        """,
    f"{CLIENT}/shared/option-view.model.ts": """\
        export interface OptionView {
            text: string;
        }
        """,
    # Not wire models: a static member type, and a service whose type argument is a wire model.
    f"{CLIENT}/shared/registry.model.ts": """\
        export class Registry {
            size = 0;
        }
        """,
    f"{CLIENT}/manage/quiz-view-paging.service.ts": """\
        import { QuizView } from 'app/quiz/shared/quiz-view.model';
        export class QuizViewPagingService extends PagingService<QuizView> {
        }
        """,
    # Wire model through its name and file name (4 code lines). It imports generated models, but wire precedes mapping.
    f"{CLIENT}/shared/quiz-submission.dto.ts": """\
        import { QuizDetails } from 'app/openapi/model/quiz-details';
        export class QuizSubmissionDTO {
            details?: QuizDetails;
        }
        """,
    # Domain model: reported, not counted.
    f"{CLIENT}/shared/quiz.model.ts": """\
        export class Quiz {
            id?: number;
        }
        """,
    # Mapping code: toQuiz (5 code lines, through a local alias of a generated model), the helper it calls (3), and an arrow function (2).
    # The interface and the unused helper are not mapping code.
    f"{CLIENT}/shared/generated-quiz.util.ts": """\
        import type { QuizDetails } from 'app/openapi/model/quiz-details';
        import type { QuizQuestionDetails as GeneratedQuestion } from 'app/openapi/model/quiz-question-details';
        import { Quiz } from 'app/quiz/shared/quiz.model';

        /** Every generated shape of a quiz. */
        type GeneratedQuiz = QuizDetails | { legacy: true };

        /** A declaration that names a generated model. */
        export interface QuizViewModel {
            details: QuizDetails;
        }

        function copyId(target: { id?: number }, source: { id?: number }): void {
            target.id = source.id;
        }

        function unusedHelper(): number {
            return 1;
        }

        /** Converts the generated model. */
        export function toQuiz(details: GeneratedQuiz): Quiz {
            const quiz = new Quiz();
            copyId(quiz, details);
            return quiz;
        }

        export const toQuestionText = (question: GeneratedQuestion, quiz: Quiz): string =>
            `${quiz.id}: ${question.text}`;
        """,
    # Mapping code in a component method (4 code lines).
    f"{CLIENT}/manage/quiz-detail.component.ts": """\
        import { QuizDetails } from 'app/openapi/model/quiz-details';
        import { Quiz } from 'app/quiz/shared/quiz.model';

        export class QuizDetailComponent {
            quiz?: Quiz;

            onLoad(details: QuizDetails): void {
                this.quiz = new Quiz();
                this.quiz.id = details.id;
            }
        }
        """,
    # Mapping code for the generated model of another API (4 code lines): reported, not counted. The method it calls is no conversion helper.
    f"{CLIENT}/manage/quiz-ai.service.ts": """\
        import { GenerationRequest } from 'app/openapi/model/generation-request';
        import { Quiz } from 'app/quiz/shared/quiz.model';

        export class QuizAiService {
            toRequest(quiz: Quiz): GenerationRequest {
                this.log(quiz);
                return { title: `${quiz.id}` };
            }

            log(quiz: Quiz): void {
                console.log(quiz);
            }
        }
        """,
    # Excluded: test files and the modeling service of decision D24.
    f"{CLIENT}/manage/quiz.service.spec.ts": """\
        export class Spec {
            private http = inject(HttpClient);
            run() {
                return this.http.get('api/quiz/quiz-exercises/1');
            }
        }
        """,
    f"{CLIENT}/manage/apollon-diagram.service.ts": """\
        export class ApollonDiagramService {
            private http = inject(HttpClient);
            run() {
                return this.http.get('api/quiz/quiz-exercises/1');
            }
        }
        """,
}


@unittest.skipUnless(shutil.which("git") and shutil.which("scc"), "needs git and scc")
class MeasureCommitTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.directory = tempfile.TemporaryDirectory()
        root = Path(cls.directory.name)
        for path, content in FIXTURE_FILES.items():
            file = root / path
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text(textwrap.dedent(content))

        def run(*args):
            subprocess.run(["git", "-c", "user.name=Test", "-c", "user.email=test@example.com", "-c", "commit.gpgsign=false", *args], cwd=root, check=True, capture_output=True)

        run("init", "-q")
        run("add", ".")
        run("commit", "-q", "--no-verify", "-m", "Fixture")

        cls.original_root = track_c.REPO_ROOT
        track_c.REPO_ROOT = root
        cls.result = track_c.measure_commit("HEAD")

    @classmethod
    def tearDownClass(cls):
        track_c.REPO_ROOT = cls.original_root
        cls.directory.cleanup()

    def operations(self, **criteria):
        return sorted(f"{row['method']} {row['path']}" for row in self.result["openapi"]["operations"] if all(row[key] == value for key, value in criteria.items()))

    def test_controller_operations(self):
        self.assertEqual(self.operations(), sorted([
            "GET /api/quiz/admin/stats",
            "GET /api/quiz/quiz-exercises/{}",
            "GET /api/quiz/quiz-exercises/{}",  # alias in the second controller
            "PUT /api/quiz/quiz-exercises/{}",
            "DELETE /api/quiz/quiz-exercises/{}",
            "POST /api/quiz/quiz-exercises/{}/join",
            "GET /api/quiz/quiz-exercises/{}/legacy",
            "HEAD /api/quiz/quiz-exercises/{}/legacy",
            "POST /api/quiz/quiz-exercises/{}/start-batch",
        ]))
        handlers = {(row["method"], row["raw_path"], row["controller"]): row["handler"] for row in self.result["openapi"]["operations"]}
        self.assertEqual(handlers[("PUT", "/api/quiz/quiz-exercises/{id}", "QuizResource")], "updateQuiz")
        self.assertEqual(handlers[("GET", "/api/quiz/quiz-exercises/{exerciseId}", "QuizAdminResource")], "alias")
        self.assertEqual(self.result["openapi"]["warnings"], [f"{CONTROLLER}/QuizResource.java: unresolved method mapping QUIZ_PATH"])

    def test_exclusions(self):
        self.assertEqual(self.operations(excluded="hidden"), ["DELETE /api/quiz/quiz-exercises/{}"])
        self.assertEqual(self.operations(excluded="paths-to-exclude /api/quiz/quiz-exercises/*/start-batch"), ["POST /api/quiz/quiz-exercises/{}/start-batch"])
        self.assertEqual(self.operations(scanned=False), [])

    def test_coverage(self):
        openapi = self.result["openapi"]
        self.assertEqual(openapi["spec_path"], "config/openapi/openapi.yaml")
        self.assertEqual(openapi["spec_quiz_operations"], 5)
        self.assertEqual(openapi["controller_operations"], 8)  # the alias has the same method and path as getQuiz
        self.assertEqual(openapi["eligible_operations"], 6)
        self.assertEqual(openapi["covered_operations"], 4)
        self.assertEqual(openapi["coverage"], 0.6667)
        self.assertEqual(openapi["missing"], ["GET /api/quiz/quiz-exercises/{}/legacy", "HEAD /api/quiz/quiz-exercises/{}/legacy"])
        self.assertEqual(openapi["stale_in_spec"], ["GET /api/quiz/quiz-exercises/{}/removed"])

    def test_manual_http_calls(self):
        client = self.result["client"]
        calls = {(call["verb"], call["url"]): call for call in client["http_calls"]}
        self.assertEqual(sorted(calls), [
            ("GET", "api/core/courses"),
            ("GET", "api/quiz/quiz-exercises/{}"),
            ("POST", "api/quiz/exercises/{}/submissions/live"),
            ("REQUEST", "api/core/quiz-exercises/{}/legacy"),
        ])
        self.assertEqual({call["file"] for call in client["http_calls"]}, {"manage/quiz.service.ts"})
        self.assertEqual(calls[("GET", "api/quiz/quiz-exercises/{}")]["response_types"], ["QuizView"])
        self.assertEqual(calls[("POST", "api/quiz/exercises/{}/submissions/live")]["body_types"], ["QuizSubmissionDTO"])
        self.assertEqual(calls[("REQUEST", "api/core/quiz-exercises/{}/legacy")]["target"], "quiz")
        self.assertEqual((client["manual_quiz_call_count"], client["manual_other_call_count"], client["manual_unknown_call_count"]), (3, 1, 0))

    def test_integration_code_categories(self):
        client = self.result["client"]
        self.assertEqual(client["client_files"], 14)
        self.assertEqual(client["http_code"]["files"], ["manage/quiz.service.ts"])
        self.assertEqual(client["http_code"]["methods"], 3)
        self.assertEqual(client["http_code"]["loc"], 10)
        self.assertEqual(client["domain_models"]["files"], ["shared/quiz.model.ts", "shared/registry.model.ts"])
        self.assertEqual(client["generated_api_users"]["files"], ["manage/quiz-api.service.ts"])
        self.assertEqual(client["manual_integration_loc"], 10 + 28 + 14)

    def test_wire_models_follow_properties_parents_and_subclasses(self):
        wire = self.result["client"]["wire_models"]
        self.assertEqual(wire["types"], ["BaseView", "ChoiceQuestionView", "OptionView", "QuestionView", "QuizSubmissionDTO", "QuizView"])
        self.assertEqual(wire["files"], ["shared/base-view.model.ts", "shared/choice-question-view.model.ts", "shared/option-view.model.ts",
                                         "shared/question-view.model.ts", "shared/quiz-submission.dto.ts", "shared/quiz-view.model.ts"])
        self.assertEqual(wire["loc"], 8 + 3 + 5 + 5 + 3 + 4)

    def test_mapping_code_counts_converting_functions(self):
        mapping = self.result["client"]["mapping_code"]
        functions = {(function["file"], function["name"]): function for function in mapping["functions"]}
        self.assertEqual(sorted(functions), [("manage/quiz-detail.component.ts", "onLoad"), ("shared/generated-quiz.util.ts", "copyId"),
                                             ("shared/generated-quiz.util.ts", "toQuestionText"), ("shared/generated-quiz.util.ts", "toQuiz")])
        self.assertEqual({name: function["loc"] for (_, name), function in functions.items()}, {"onLoad": 4, "copyId": 3, "toQuestionText": 2, "toQuiz": 5})
        self.assertEqual(functions[("shared/generated-quiz.util.ts", "toQuiz")]["generated_types"], ["QuizDetails"])
        self.assertEqual(functions[("shared/generated-quiz.util.ts", "toQuestionText")]["generated_types"], ["QuizQuestionDetails"])
        self.assertTrue(functions[("shared/generated-quiz.util.ts", "copyId")]["called_by_mapping"])
        self.assertEqual(mapping["loc"], 14)

    def test_mapping_code_of_other_apis_is_reported_separately(self):
        other = self.result["client"]["other_api_mapping_code"]
        self.assertEqual([(function["name"], function["loc"], function["generated_types"]) for function in other["functions"]], [("toRequest", 4, ["GenerationRequest"])])

    def test_springdoc_configuration(self):
        self.assertEqual(track_c.springdoc_configuration("HEAD"), (["de.tum.cit.aet.artemis.core.web", "de.tum.cit.aet.artemis.quiz.web"], ["/api/quiz/quiz-exercises/*/start-batch", "/api/other/**"]))


class ReportProvenanceTest(unittest.TestCase):

    def test_report_rejects_measurements_of_another_script_version(self):
        with tempfile.TemporaryDirectory() as directory:
            commits = Path(directory) / "commits"
            commits.mkdir()
            (commits / ("a" * 40 + ".json")).write_text(json.dumps({"script_version": "stale"}))
            with self.assertRaises(SystemExit) as exit_:
                track_c.command_report(argparse.Namespace(out=directory))
            self.assertIn("aaaaaaaaaaa (stale)", str(exit_.exception.code))
            self.assertFalse((Path(directory) / "summary.md").exists())

    def test_report_rejects_an_empty_folder(self):
        with tempfile.TemporaryDirectory() as directory:
            with self.assertRaises(SystemExit) as exit_:
                track_c.command_report(argparse.Namespace(out=directory))
            self.assertIn("no measurements", str(exit_.exception.code))


if __name__ == "__main__":
    unittest.main()
