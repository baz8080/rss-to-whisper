import os
import subprocess
import sys
import tempfile
import textwrap
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import check_style  # noqa: E402

SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "check_style.py")


def kotlin(source, changed=None, authors=frozenset()):
    text = textwrap.dedent(source)
    lines = changed or set(range(1, text.count("\n") + 2))
    return [(finding.line, finding.message) for finding in check_style.findings_for_file("A.kt", text, lines, authors)]


def python(source, changed=None, authors=frozenset()):
    text = textwrap.dedent(source)
    lines = changed or set(range(1, text.count("\n") + 2))
    return [(finding.line, finding.message) for finding in check_style.findings_for_file("a.py", text, lines, authors)]


def names(findings):
    return [message.split("'")[1] for _, message in findings if message.startswith("one-letter")]


class KotlinNames(unittest.TestCase):
    def test_refuses_one_letter_val_and_var(self):
        self.assertEqual(names(kotlin("val x = 1\nvar y = 2\n")), ["x", "y"])

    def test_allows_counter_vars_but_not_counter_vals(self):
        self.assertEqual(names(kotlin("var i = 0\nval j = 1\n")), ["j"])

    def test_refuses_for_loop_names_except_counters(self):
        self.assertEqual(names(kotlin("for (i in 0 until n) {}\nfor (w in words) {}\n")), ["w"])

    def test_refuses_destructuring(self):
        self.assertEqual(names(kotlin("val (a, second) = pair\nfor ((k, value) in map) {}\n")), ["a", "k"])

    def test_refuses_catch_e_like_any_other_letter(self):
        self.assertEqual(names(kotlin("try {} catch (e: Exception) {}\ntry {} catch (x: Exception) {}\n")), ["e", "x"])

    def test_refuses_parameters_inline_and_one_per_line(self):
        source = """\
            fun f(a: Int, count: Int, b: String) = 1
            fun g(
                c: Int,
                private val d: Long,
            ) = 1
        """
        self.assertEqual(names(kotlin(source)), ["a", "b", "c", "d"])

    def test_leaves_type_parameters_alone(self):
        self.assertEqual(names(kotlin("fun <T : Any, R> f(value: T): R = TODO()\n")), [])

    def test_allows_one_line_lambda_parameters(self):
        self.assertEqual(names(kotlin("val ids = items.map { x -> x.id }\n")), [])

    def test_allows_a_one_line_lambda_on_a_line_that_opens_a_block(self):
        self.assertEqual(names(kotlin("if (words.any { w -> w.isBlank() }) {\n}\n")), [])

    def test_refuses_lambda_parameters_of_a_block_that_opens_at_line_end(self):
        source = """\
            items.forEach { x ->
                println(x)
            }
            pairs.forEach { (a, b) ->
                println(a)
            }
        """
        self.assertEqual(names(kotlin(source)), ["x", "a", "b"])

    def test_ignores_strings_comments_and_templates(self):
        source = '''\
            val message = "val x = 1 and for (y in z)"
            // val q = 2
            /* val r = 3 /* nested */ val s = 4 */
            val raw = """
                val t = 5
            """
            val template = "${'$'}{items.map { v -> v }} done"
            val letter = 'x'
        '''
        self.assertEqual(names(kotlin(source)), [])

    def test_only_looks_at_changed_lines(self):
        self.assertEqual(names(kotlin("val x = 1\nval y = 2\n", changed={2})), ["y"])

    def test_leaves_member_access_alone(self):
        self.assertEqual(names(kotlin("val count = a.size\n")), [])


class KotlinComments(unittest.TestCase):
    def test_refuses_issue_and_pr_numbers(self):
        findings = kotlin('// as #104 wrote it\n// See PR 12\nval colour = "#123"\n')
        self.assertEqual([line for line, _ in findings], [1, 2])

    def test_refuses_a_person_with_a_date(self):
        findings = kotlin("// Barry changed this on 2024-05-01\n", authors={"Barry"})
        self.assertIn("person and a date", findings[0][1])

    def test_refuses_a_mention_with_a_date(self):
        self.assertTrue(kotlin("// @someone, March 3, 2025\n"))

    def test_allows_a_date_without_a_person(self):
        self.assertEqual(kotlin("// The episode of 2019-03-13 loops at 6:14.\n", authors={"Barry"}), [])

    def test_kdoc_tags_are_not_mentions(self):
        self.assertEqual(kotlin("/** @return the 2024-01-01 cutoff */\n"), [])

    def test_allows_a_person_without_a_date(self):
        self.assertEqual(kotlin("/** A recurring sound Barry named. */\n", authors={"Barry"}), [])


class PythonNames(unittest.TestCase):
    def test_refuses_assignments_loops_parameters_and_except(self):
        source = """\
            def run(a, count, *, b=1):
                x = 1
                first, y = pair
                for w in words:
                    pass
                try:
                    pass
                except OSError as z:
                    pass
                with open(path) as f:
                    pass
        """
        self.assertEqual(sorted(names(python(source))), ["a", "b", "f", "w", "x", "y", "z"])

    def test_refuses_except_as_e(self):
        self.assertEqual(names(python("try:\n    pass\nexcept OSError as e:\n    pass\n")), ["e"])

    def test_allows_counters_comprehensions_and_lambdas(self):
        source = """\
            for i in range(3):
                pass
            ids = [r.id for r in rows]
            rows.sort(key=lambda r: r.id)
        """
        self.assertEqual(names(python(source)), [])

    def test_refuses_parameters_on_their_own_lines(self):
        source = """\
            def run(
                a,
                count,
            ):
                pass
        """
        self.assertEqual(python(source)[0][0], 2)

    def test_reads_comments_not_strings(self):
        source = """\
            label = "#12"  # issue 7
        """
        self.assertEqual(len(python(source)), 1)


class Diff(unittest.TestCase):
    def test_parses_added_line_ranges_per_file(self):
        diff = textwrap.dedent("""\
            diff --git a/A.kt b/A.kt
            --- a/A.kt
            +++ b/A.kt
            @@ -3,0 +4,2 @@ fun f()
            +one
            +two
            @@ -9 +11 @@
            -old
            +new
            diff --git a/gone.kt b/gone.kt
            --- a/gone.kt
            +++ /dev/null
            @@ -1 +0,0 @@
            -bye
        """)
        self.assertEqual(check_style.parse_diff(diff), {"A.kt": {4, 5, 11}})

    def test_an_added_line_starting_with_two_pluses_is_not_a_header(self):
        diff = "--- a/A.kt\n+++ b/A.kt\n@@ -1,0 +2,2 @@\n+++ count\n+x\n@@ -5,0 +7 @@\n+y\n"
        self.assertEqual(check_style.parse_diff(diff), {"A.kt": {2, 3, 7}})

    def test_a_deletion_only_hunk_adds_no_lines(self):
        diff = "--- a/A.kt\n+++ b/A.kt\n@@ -4,2 +3,0 @@\n-a\n-b\n"
        self.assertEqual(check_style.parse_diff(diff), {"A.kt": set()})


class EndToEnd(unittest.TestCase):
    def run_check(self, directory, *args):
        environment = {key: value for key, value in os.environ.items() if key != "GITHUB_EVENT_NAME"}
        return subprocess.run(
            [sys.executable, SCRIPT, *args], cwd=directory, env=environment, capture_output=True, text=True
        )

    def git(self, directory, *args):
        subprocess.run(["git", *args], cwd=directory, check=True, capture_output=True)

    def init(self, directory):
        self.git(directory, "init", "-q", "-b", "main")
        self.git(directory, "config", "user.email", "test@example.com")
        self.git(directory, "config", "user.name", "Test Person")

    def test_flags_only_new_lines_and_untracked_files(self):
        with tempfile.TemporaryDirectory() as directory:
            self.init(directory)
            with open(os.path.join(directory, "A.kt"), "w") as file:
                file.write("val x = 1\n")
            self.git(directory, "add", ".")
            self.git(directory, "commit", "-qm", "start")
            self.git(directory, "checkout", "-qb", "topic")
            with open(os.path.join(directory, "A.kt"), "a") as file:
                file.write("val y = 2\n")
            with open(os.path.join(directory, "b.py"), "w") as file:
                file.write("z = 3\n")
            result = self.run_check(directory)
            self.assertEqual(result.returncode, 1, result.stderr)
            self.assertIn("A.kt:2: one-letter name 'y'", result.stdout)
            self.assertIn("b.py:1: one-letter name 'z'", result.stdout)
            self.assertNotIn("'x'", result.stdout)
            self.assertEqual(self.run_check(directory, "A.kt").stdout.count("\n"), 1)

    def test_clean_branch_exits_zero(self):
        with tempfile.TemporaryDirectory() as directory:
            self.init(directory)
            self.git(directory, "commit", "-q", "--allow-empty", "-m", "start")
            self.assertEqual(self.run_check(directory).returncode, 0)

    def test_exits_two_when_it_cannot_look(self):
        with tempfile.TemporaryDirectory() as directory:
            self.assertEqual(self.run_check(directory).returncode, 2)


if __name__ == "__main__":
    unittest.main()
