from pathlib import Path
import io
import sys
import unittest
from contextlib import redirect_stdout

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import ci_labels
from ci_labels import apply, base_name, failed_jobs, verify, is_selected, main, parse_options, test_jvm


def job(job_id, name, status="manual", stage="tests", allow_failure=True):
    return {
        "id": job_id,
        "name": name,
        "status": status,
        "stage": stage,
        "allow_failure": allow_failure,
        "web_url": f"https://gitlab/jobs/{job_id}",
    }


class FakeGitLab:
    def __init__(self, *snapshots, failing_plays=()):
        self.snapshots = list(snapshots)
        self.failing_plays = set(failing_plays)
        self.played = []
        self.canceled = False

    def jobs(self, scopes=()):
        jobs = self.snapshots.pop(0) if len(self.snapshots) > 1 else self.snapshots[0]
        return [job for job in jobs if not scopes or job["status"] in scopes]

    def cancel_pipeline(self):
        self.canceled = True

    def play(self, job_id):
        if job_id in self.failing_plays:
            raise RuntimeError("403 Forbidden")
        self.played.append(job_id)


def quiet(function, *args, **kwargs):
    with redirect_stdout(io.StringIO()):
        return function(*args, **kwargs)


class ParsingTest(unittest.TestCase):
    def test_parse_options(self):
        self.assertEqual(parse_options(None), set())
        self.assertEqual(parse_options(""), set())
        self.assertEqual(parse_options("jvm:all, jvm:zulu8,,tests:flaky"), {"jvm:all", "jvm:zulu8", "tests:flaky"})

    def test_base_name(self):
        self.assertEqual(base_name("test_base: [zulu8, 1/4]"), "test_base")
        self.assertEqual(base_name("test_flaky_inst 1/6"), "test_flaky_inst")
        self.assertEqual(base_name("test_smoke_semeru8_debugger"), "test_smoke_semeru8_debugger")

    def test_test_jvm(self):
        self.assertEqual(test_jvm("test_base: [zulu8, 1/4]"), "zulu8")
        self.assertEqual(test_jvm("test_smoke_graalvm: [graalvm17]"), "graalvm17")
        self.assertIsNone(test_jvm("agent_integration_tests"))


def arm64(job_id, name, **kwargs):
    return job(job_id, name, stage="tests-arm64", **kwargs)


class SelectionTest(unittest.TestCase):
    def test_all_jvms_selects_amd64_test_jobs_only(self):
        options = {"jvm:all"}
        self.assertTrue(is_selected(job(1, "test_inst: [ibm8, 3/12]"), options))
        self.assertFalse(is_selected(job(2, "agent_integration_tests"), options))
        self.assertFalse(is_selected(job(3, "test_flaky_inst 1/6"), options))
        self.assertFalse(is_selected(arm64(4, "test_base_arm64: [zulu17, 1/4]"), options))
        self.assertFalse(is_selected(job(5, "spotless", stage="build"), options))

    def test_jvm_label_selects_matching_jvm_only(self):
        options = {"jvm:zulu8"}
        self.assertTrue(is_selected(job(1, "test_base: [zulu8, 1/4]"), options))
        self.assertFalse(is_selected(job(2, "test_base: [zulu11, 1/4]"), options))
        self.assertFalse(is_selected(job(3, "test_base: [8, 1/4]"), options))

    def test_arm64_selects_default_jvms(self):
        options = {"arch:arm64"}
        self.assertTrue(is_selected(arm64(1, "test_base_arm64: [17, 1/4]"), options))
        self.assertTrue(is_selected(arm64(2, "test_smoke_graalvm_arm64: [graalvm21]"), options))
        self.assertFalse(is_selected(arm64(3, "test_base_arm64: [semeru17, 1/4]"), options))
        self.assertFalse(is_selected(arm64(4, "test_base_arm64: [11, 1/4]"), options))
        self.assertFalse(is_selected(job(5, "test_base: [semeru17, 1/4]"), options))

    def test_arm64_adds_labeled_jvms_on_both_architectures(self):
        options = {"arch:arm64", "jvm:zulu11"}
        self.assertTrue(is_selected(arm64(1, "test_base_arm64: [zulu11, 1/4]"), options))
        self.assertTrue(is_selected(job(2, "test_base: [zulu11, 1/4]"), options))
        self.assertTrue(is_selected(arm64(3, "test_base_arm64: [21, 1/4]"), options))

    def test_arm64_all_jvms_needs_jvm_11_for_java_11(self):
        self.assertTrue(is_selected(arm64(1, "test_base_arm64: [semeru17, 1/4]"), {"arch:arm64", "jvm:all"}))
        self.assertFalse(is_selected(arm64(2, "test_base_arm64: [zulu11, 1/4]"), {"arch:arm64", "jvm:all"}))
        self.assertTrue(is_selected(arm64(3, "test_base_arm64: [zulu11, 1/4]"), {"arch:arm64", "jvm:all", "jvm:11"}))

    def test_flaky_label(self):
        self.assertTrue(is_selected(job(1, "test_flaky: [:smokeTest, 1/4]"), {"tests:flaky"}))
        self.assertTrue(is_selected(job(2, "test_flaky_inst 2/6"), {"tests:flaky"}))
        self.assertFalse(is_selected(job(3, "test_base: [zulu8, 1/4]"), {"tests:flaky"}))


class ApplyTest(unittest.TestCase):
    def test_skip_cancels_the_pipeline(self):
        gitlab = FakeGitLab([job(1, "test_base: [zulu8, 1/4]")])
        self.assertEqual(quiet(apply, gitlab, {"skip", "jvm:all"}), 0)
        self.assertTrue(gitlab.canceled)
        self.assertEqual(gitlab.played, [])

    def test_plays_selected_manual_jobs_once_created(self):
        gitlab = FakeGitLab(
            [job(1, "test_base: [zulu8, 1/4]", status="created"), job(2, "test_base: [8, 1/4]", status="created")],
            [job(1, "test_base: [zulu8, 1/4]"), job(2, "test_base: [8, 1/4]", status="pending")],
            [job(1, "test_base: [zulu8, 1/4]", status="pending"), job(2, "test_base: [8, 1/4]", status="running")],
        )
        sleeps = []
        self.assertEqual(quiet(apply, gitlab, {"jvm:all"}, sleep=sleeps.append), 0)
        self.assertEqual(gitlab.played, [1])
        self.assertEqual(len(sleeps), 1)

    def test_ignores_jobs_already_running_or_skipped(self):
        gitlab = FakeGitLab([job(1, "test_base: [8, 1/4]", status="running"), job(2, "test_base: [zulu8, 1/4]", status="skipped")])
        self.assertEqual(quiet(apply, gitlab, {"jvm:all"}, sleep=self.fail), 0)
        self.assertEqual(gitlab.played, [])

    def test_play_failure_fails_after_starting_the_other_jobs(self):
        gitlab = FakeGitLab([job(1, "test_base: [zulu8, 1/4]"), job(2, "test_base: [zulu8, 2/4]")], failing_plays={1})
        self.assertEqual(quiet(apply, gitlab, {"jvm:zulu8"}), 1)
        self.assertEqual(gitlab.played, [2])

    def test_times_out_waiting_for_created_jobs(self):
        gitlab = FakeGitLab([job(1, "test_base: [zulu8, 1/4]", status="created")])
        now = [0]

        def sleep(seconds):
            now[0] += seconds

        result = quiet(apply, gitlab, {"jvm:zulu8"}, sleep=sleep, clock=lambda: now[0])
        self.assertEqual(result, 1)
        self.assertGreaterEqual(now[0], ci_labels.POLL_TIMEOUT_SECONDS)

    def test_warns_about_unknown_labels(self):
        gitlab = FakeGitLab([job(1, "test_base: [zulu8, 1/4]", status="running")])
        output = io.StringIO()
        with redirect_stdout(output):
            apply(gitlab, {"jvm:ubuntu17", "jvm:zulu8"})
        self.assertIn("'ci: jvm ubuntu17' matches no job", output.getvalue())

    def test_script_options_are_known(self):
        gitlab = FakeGitLab([job(1, "test_base: [zulu8, 1/4]", status="running")])
        output = io.StringIO()
        with redirect_stdout(output):
            self.assertEqual(apply(gitlab, {"tests:rerun", "cache:skip", "logs:debug"}), 0)
        self.assertNotIn("WARNING", output.getvalue())
        self.assertEqual(gitlab.played, [])
        self.assertNotIn("zulu8' matches", output.getvalue())


class VerifyTest(unittest.TestCase):
    def test_fails_on_started_job_failure_only(self):
        jobs = [
            job(1, "test_base: [zulu8, 1/4]", status="failed"),
            job(2, "test_base: [8, 1/4]", status="failed", allow_failure=False),
            job(3, "test_base: [zulu8, 2/4]", status="success"),
            job(4, "test_flaky_inst 1/6", status="failed"),
            job(5, "test_base: [ibm8, 1/4]", status="manual"),
            arm64(6, "test_base_arm64: [zulu8, 1/4]", status="failed"),
        ]
        failed = failed_jobs(jobs, {"jvm:zulu8", "tests:flaky", "arch:arm64"})
        self.assertEqual([job["name"] for job in failed], ["test_base: [zulu8, 1/4]"])
        self.assertEqual(quiet(verify, FakeGitLab(jobs), {"jvm:zulu8"}), 1)
        self.assertEqual(quiet(verify, FakeGitLab(jobs), {"tests:flaky"}), 0)

    def test_links_the_failed_jobs(self):
        output = io.StringIO()
        with redirect_stdout(output):
            verify(FakeGitLab([job(7, "test_base: [zulu8, 1/4]", status="failed")]), {"jvm:zulu8"})
        self.assertIn("ERROR: test_base: [zulu8, 1/4] failed: https://gitlab/jobs/7", output.getvalue())


class MainTest(unittest.TestCase):
    def test_no_label_needs_no_token(self):
        self.assertEqual(quiet(main, ["ci_labels.py", "apply"], {"PR_CI_LABELS": ""}), 0)
        self.assertEqual(quiet(main, ["ci_labels.py", "verify"], {}), 0)

    def test_label_requires_token(self):
        env = {"PR_CI_LABELS": "jvm:all", "CI_API_V4_URL": "https://gitlab", "CI_PROJECT_ID": "1", "CI_PIPELINE_ID": "2"}
        with self.assertRaises(SystemExit):
            quiet(main, ["ci_labels.py", "apply"], env)

    def test_usage(self):
        self.assertEqual(quiet(main, ["ci_labels.py"], {}), 2)


if __name__ == "__main__":
    unittest.main()
