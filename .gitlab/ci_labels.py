#!/usr/bin/env python3
"""Apply the `ci:` pull request labels to the current GitLab pipeline.

GitLab evaluates job rules when it creates a pipeline, before PR labels can be read. On branches,
the optional test jobs are therefore created as manual jobs, and this tool starts the ones selected
by the labels, or cancels the pipeline for `ci: skip`.

Labels, written by .gitlab/ci_labels.sh as `<area>:<value>` options (`ci: jvm zulu8` is `jvm:zulu8`):
  ci: skip           Cancel the pipeline.
  ci: jvm all        Add every JVM (arm64 Java 11 JVMs still need `ci: jvm 11`, as they are slow).
  ci: jvm <testJvm>  Add a JVM, named as in the testJvm matrix.
  ci: arch arm64     Also run the arm64 tests, on the default JVMs and the added ones.
  ci: tests flaky    Run the flaky tests.
The `ci: tests rerun`, `ci: cache skip` and `ci: logs debug` labels are read by the job scripts, which
get PR_CI_LABELS by needing fetch_ci_labels.

Usage:
  ci_labels.py apply  Cancel the pipeline or start the selected manual jobs.
  ci_labels.py verify Fail if any started amd64 job failed, as started jobs are allowed to fail.

Environment:
  PR_CI_LABELS      Comma-separated options, written by .gitlab/ci_labels.sh.
  GITLAB_API_TOKEN  GitLab token allowed to cancel pipelines and play jobs (only read with labels).
  CI_API_V4_URL, CI_PROJECT_ID, CI_PIPELINE_ID  Predefined GitLab variables.
"""

import json
import os
import re
import sys
import time
import urllib.request

SKIP = "skip"
ALL_JVMS = "jvm:all"
ARM64 = "arch:arm64"
FLAKY = "tests:flaky"
# Options read by the job scripts instead of this tool.
SCRIPT_OPTIONS = {"tests:rerun", "cache:skip", "logs:debug"}
KNOWN_OPTIONS = {SKIP, ALL_JVMS, ARM64, FLAKY} | SCRIPT_OPTIONS
AMD64_STAGE = "tests"
ARM64_STAGE = "tests-arm64"
FLAKY_JOBS = {"test_flaky", "test_flaky_inst"}
# The arm64 JVMs started by `ci: arch arm64` without `ci: jvm` labels, for every arm64 job. The graalvm entries
# cover test_smoke_graalvm_arm64, and Java 11 is opt-in as the .test_job_arm64 rules only make it manual.
ARM64_DEFAULT_JVMS = {"17", "21", "25", "tip", "graalvm17", "graalvm21", "graalvm25"}
POLL_INTERVAL_SECONDS = 30
POLL_TIMEOUT_SECONDS = 60 * 60


def parse_options(value):
    """Parses the comma-separated options.

    @param value: the PR_CI_LABELS value, possibly empty or None.
    @return: the set of options.
    """
    return {option.strip() for option in (value or "").split(",") if option.strip()}


def base_name(job_name):
    """Strips the matrix and parallel suffixes from a job name.

    @param job_name: a job name like "test_base: [zulu8, 1/4]" or "test_flaky_inst 1/6".
    @return: the job name as declared in .gitlab-ci.yml, like "test_base".
    """
    name = job_name.split(":", 1)[0]
    return re.sub(r"\s+\d+/\d+$", "", name)


def test_jvm(job_name):
    """Extracts the testJvm from a test job name, as it is the first matrix variable.

    @param job_name: a job name like "test_base: [zulu8, 1/4]".
    @return: the testJvm, like "zulu8", or None without matrix.
    """
    match = re.search(r"\[([^,\]]*)", job_name)
    return match.group(1).strip() if match else None


def is_selected(job, options):
    """Tells whether the labels select a test job.

    JVM labels add JVMs to the default ones. Jobs that already run are selected too: they are never
    manual, so they are neither started nor checked by verify.

    @param job: a GitLab job, with "name" and "stage".
    @param options: the options.
    @return: True if the job is selected by the labels.
    """
    stage = job["stage"]
    if stage == ARM64_STAGE and ARM64 not in options:
        return False
    if stage not in (AMD64_STAGE, ARM64_STAGE):
        return False
    if base_name(job["name"]) in FLAKY_JOBS:
        return FLAKY in options
    jvm = test_jvm(job["name"])
    if jvm is None:
        return False
    if "jvm:" + jvm in options:
        return True
    if stage == ARM64_STAGE:
        if jvm in ARM64_DEFAULT_JVMS:
            return True
        if jvm.endswith("11") and "jvm:11" not in options:
            return False
    return ALL_JVMS in options


def unknown_options(jobs, options):
    """Finds the options matching neither a keyword nor a JVM of the pipeline.

    @param jobs: the pipeline jobs.
    @param options: the options.
    @return: the sorted unknown options.
    """
    known = set(KNOWN_OPTIONS)
    for job in jobs:
        if job["stage"] in (AMD64_STAGE, ARM64_STAGE) and test_jvm(job["name"]):
            known.add("jvm:" + test_jvm(job["name"]))
    return sorted(options - known)


def failed_jobs(jobs, options):
    """Finds the started amd64 jobs that failed.

    Started manual jobs are the selected ones allowed to fail, as their rule sets allow_failure.
    arm64 jobs are non-blocking by design, and flaky jobs continue on failure.

    @param jobs: the latest attempt of each pipeline job.
    @param options: the options.
    @return: the failed jobs, sorted by name.
    """
    return sorted(
        (
            job
            for job in jobs
            if job["stage"] == AMD64_STAGE
            and is_selected(job, options)
            and base_name(job["name"]) not in FLAKY_JOBS
            and job.get("allow_failure")
            and job["status"] == "failed"
        ),
        key=lambda job: job["name"],
    )


class GitLab:
    """Minimal GitLab API client for the current pipeline."""

    def __init__(self, env):
        self.api_url = env["CI_API_V4_URL"]
        self.project_id = env["CI_PROJECT_ID"]
        self.pipeline_id = env["CI_PIPELINE_ID"]
        self.token = env.get("GITLAB_API_TOKEN")
        if not self.token:
            raise SystemExit("GITLAB_API_TOKEN is required to apply ci labels")

    def request(self, method, path):
        """Sends an API request.

        @param method: the HTTP method.
        @param path: the path relative to the project API URL.
        @return: the decoded JSON body, and the response headers.
        """
        url = f"{self.api_url}/projects/{self.project_id}/{path}"
        request = urllib.request.Request(url, method=method, headers={"PRIVATE-TOKEN": self.token})
        with urllib.request.urlopen(request, timeout=60) as response:
            return json.load(response), response.headers

    def jobs(self, scopes=()):
        """Lists the latest attempt of each pipeline job.

        @param scopes: the job statuses to list, or every status if empty.
        @return: the pipeline jobs.
        """
        scope_query = "".join(f"&scope[]={scope}" for scope in scopes)
        jobs, page = [], "1"
        while page:
            body, headers = self.request(
                "GET", f"pipelines/{self.pipeline_id}/jobs?per_page=100&page={page}{scope_query}"
            )
            jobs.extend(body)
            page = headers.get("X-Next-Page")
        return jobs

    def cancel_pipeline(self):
        self.request("POST", f"pipelines/{self.pipeline_id}/cancel")

    def play(self, job_id):
        self.request("POST", f"jobs/{job_id}/play")


def apply(gitlab, options, sleep=time.sleep, clock=time.monotonic):
    """Cancels the pipeline or starts the selected manual jobs.

    Selected jobs stay "created" until their needs complete, so they are polled until they become
    "manual" (then played) or reach any other status (already running, or skipped).

    @param gitlab: the GitLab client.
    @param options: the options.
    @param sleep: the function waiting between polls.
    @param clock: the monotonic clock in seconds.
    @return: the process exit code.
    """
    if SKIP in options:
        print("ci: skip - canceling the pipeline")
        gitlab.cancel_pipeline()
        return 0
    deadline = clock() + POLL_TIMEOUT_SECONDS
    played, errors, warned = set(), 0, False
    while True:
        # Only the first poll lists every job, to warn about labels matching none.
        jobs = gitlab.jobs(scopes=() if not warned else ("created", "manual"))
        if not warned:
            for option in unknown_options(jobs, options):
                print(f"WARNING: 'ci: {option.replace(':', ' ')}' matches no job of this pipeline")
            warned = True
        waiting = []
        for job in jobs:
            if not is_selected(job, options) or job["id"] in played:
                continue
            if job["status"] == "manual":
                played.add(job["id"])
                try:
                    gitlab.play(job["id"])
                    print(f"Started {job['name']}")
                except Exception as e:  # keep starting the other jobs
                    errors += 1
                    print(f"ERROR: could not start {job['name']}: {e}")
            elif job["status"] == "created":
                waiting.append(job["name"])
        if not waiting:
            break
        if clock() >= deadline:
            print(f"ERROR: timed out waiting for {len(waiting)} jobs: {', '.join(waiting)}")
            return 1
        print(f"Waiting for {len(waiting)} jobs to be created")
        sleep(POLL_INTERVAL_SECONDS)
    print(f"Started {len(played) - errors} jobs")
    return 1 if errors else 0


def verify(gitlab, options):
    """Fails if any started amd64 job failed.

    @param gitlab: the GitLab client.
    @param options: the options.
    @return: the process exit code.
    """
    failed = failed_jobs(gitlab.jobs(scopes=("failed",)), options)
    for job in failed:
        print(f"ERROR: {job['name']} failed: {job.get('web_url', 'no link')}")
    return 1 if failed else 0


def main(argv, env):
    if len(argv) != 2 or argv[1] not in ("apply", "verify"):
        print(__doc__)
        return 2
    options = parse_options(env.get("PR_CI_LABELS"))
    if not options:
        print("No ci label")
        return 0
    print(f"ci labels: {', '.join(sorted(options))}")
    gitlab = GitLab(env)
    return apply(gitlab, options) if argv[1] == "apply" else verify(gitlab, options)


if __name__ == "__main__":
    sys.exit(main(sys.argv, os.environ))
