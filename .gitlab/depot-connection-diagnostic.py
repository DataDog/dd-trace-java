"""Compare Depot endpoints from one dd-trace-java CI job."""

import concurrent.futures
from datetime import datetime, timezone
import http.client
import os
from pathlib import Path
import statistics
import subprocess
import tempfile
import time
from urllib.parse import urlsplit

TASK = ":dd-java-agent:instrumentation:mule-4.5:extractLatestMuleServices"
ARTIFACTS = (
    "org/scala-lang/scala-reflect/2.11.12/scala-reflect-2.11.12.jar",
    "jakarta/activation/jakarta.activation-api/2.1.4/jakarta.activation-api-2.1.4.jar",
    "com/sun/activation/javax.activation/1.2.0/javax.activation-1.2.0.jar",
    "org/latencyutils/LatencyUtils/2.0.3/LatencyUtils-2.0.3.jar",
    "org/apache/maven/plugins/maven-surefire-plugin/3.6.1/maven-surefire-plugin-3.6.1.jar",
)


def repository_url(variable, allowed_hosts):
    url = os.environ[variable].rstrip("/")
    parsed = urlsplit(url)
    if (
        parsed.scheme != "https"
        or parsed.hostname not in allowed_hosts
        or parsed.port not in (None, 443)
        or parsed.username is not None
        or parsed.password is not None
        or parsed.query
        or parsed.fragment
        or parsed.path != "/magicmirror/magicmirror/@current"
    ):
        raise ValueError(f"{variable} must point to the expected Depot Maven repository")
    return url


def head_requests(base_url, reuse, paths):
    endpoint = urlsplit(base_url)
    connection = http.client.HTTPSConnection(endpoint.hostname, endpoint.port, timeout=5)
    timings = []
    reused = failures = 0
    try:
        for path in paths:
            if not reuse:
                connection.close()
            was_reused = connection.sock is not None
            reused += int(was_reused)
            start = time.monotonic()
            phase = "connect"
            try:
                if not was_reused:
                    connection.connect()
                phase = "send"
                connection.request("HEAD", f"{endpoint.path}/{path}")
                phase = "response"
                with connection.getresponse() as response:
                    response.read()
                    status = response.status
                timings.append((time.monotonic() - start) * 1000)
                if status != 200:
                    failures += 1
                    print(f"{datetime.now(timezone.utc).isoformat()} HEAD {base_url}/{path}: HTTP {status}")
            except (OSError, http.client.HTTPException) as error:
                failures += 1
                print(
                    f"{datetime.now(timezone.utc).isoformat()} HEAD {base_url}/{path} "
                    f"reused={was_reused} phase={phase}: {type(error).__name__}: {error}"
                )
                connection.close()
    finally:
        connection.close()
    return reused, failures, timings


def probe(label, url, reuse, workers):
    paths = ARTIFACTS * 8
    slices = [paths[i::workers] for i in range(workers)]
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
        results = list(pool.map(lambda batch: head_requests(url, reuse, batch), slices))
    times = [ms for _, _, timings in results for ms in timings]
    reused = sum(count for count, _, _ in results)
    failures = sum(count for _, count, _ in results)
    median = f"{statistics.median(times):.1f} ms" if times else "unavailable"
    print(
        f"{label} HEAD: reuse={reuse} workers={workers} requests={len(paths)} "
        f"reused={reused} failures={failures} median={median}"
    )
    return failures


def gradle_trial(label, url, workspace, wrapper_cache):
    home = workspace / "gradle-home"
    home.mkdir(parents=True)
    (home / "wrapper").symlink_to(wrapper_cache, target_is_directory=True)
    env = os.environ | {
        "GRADLE_USER_HOME": str(home),
        "MAVEN_REPOSITORY_PROXY": f"{url}/",
        "GRADLE_PLUGIN_PROXY": f"{url}/",
        "ORG_GRADLE_PROJECT_mavenRepositoryProxy": f"{url}/",
        "ORG_GRADLE_PROJECT_gradlePluginProxy": f"{url}/",
        "MVNW_REPOURL": url,
    }
    print(f"{datetime.now(timezone.utc).isoformat()} starting {label} Gradle trial")
    result = subprocess.run(
        [
            "timeout", "--kill-after=10s", "8m",
            "./gradlew", TASK, "--no-daemon", "--no-build-cache",
            "--no-configuration-cache", "--rerun-tasks", "--console=plain",
            "--stacktrace", "--parallel", f"--max-workers={env.get('GRADLE_WORKERS', '4')}",
            "--project-cache-dir", str(workspace / "project-cache"),
            f"-Dmaven.repo.local={workspace / 'maven-local'}",
        ],
        env=env,
        check=False,
    )
    print(f"{label} Gradle exit code: {result.returncode}")
    return result.returncode


def main():
    allowed_hosts = set(os.environ["DEPOT_DIAGNOSTIC_ALLOWED_HOSTS"].lower().split())
    urls = {
        "staging": repository_url("DEPOT_DIAGNOSTIC_STAGING_URL", allowed_hosts),
        "production": repository_url("MAVEN_REPOSITORY_PROXY", allowed_hosts),
    }
    if urlsplit(urls["staging"]).hostname == urlsplit(urls["production"]).hostname:
        raise ValueError("The staging and production proxy hosts must be distinct")
    print(f"Commit: {os.getenv('CI_COMMIT_SHA', 'local')}")
    print(f"Runner: {os.getenv('CI_RUNNER_DESCRIPTION', 'local')}")
    subprocess.run(["./gradlew", "--version"], check=True)
    wrapper_cache = Path(os.environ["GRADLE_USER_HOME"]).resolve() / "wrapper"

    failures = []
    order = ("staging", "production", "production", "staging")
    for reuse in (False, True):
        for workers in (1, 6):
            for label in order:
                failures.append(probe(label, urls[label], reuse, workers))

    with tempfile.TemporaryDirectory(prefix="depot-diagnostic-") as tmp:
        for index, label in enumerate(order, start=1):
            failures.append(gradle_trial(label, urls[label], Path(tmp) / str(index), wrapper_cache))

    return int(any(failures))


if __name__ == "__main__":
    raise SystemExit(main())
