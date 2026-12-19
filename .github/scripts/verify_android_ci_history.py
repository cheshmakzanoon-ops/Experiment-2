#!/usr/bin/env python3
"""Check Android CI repeatability from retained GitHub REST responses and original ZIPs.

See docs/verification/android-ci-history.md. This offline check never dispatches or retries a job.
"""
from __future__ import annotations

import argparse
from collections import Counter
import json
from pathlib import Path, PurePosixPath
import re
import tarfile
from tempfile import TemporaryDirectory
from xml.etree.ElementTree import ParseError
import zipfile
import zlib

from classify_android15_reference_queue_crash import is_retryable
from collect_installed_apks import PACKAGES, TOKEN_PATTERN
from qualify_publisher_artifact import REPOSITORY, file_record, load_object, require, utc_date
from summarize_device_results import evaluate, read_results, source_inventory


BUILD = "Unit tests, static analysis and builds"
PRIMARY = "Device tests (API 35)"
LANES = {
    "Device tests (API 26)": ("26", 26, 4096),
    PRIMARY: ("35", 35, 16384),
    "Device tests (API 35 standard 4 KB)": ("35-standard-4k", 35, 4096),
    "Device tests (API 35 independent 16 KB repeat)": ("35-16k-repeat", 35, 16384),
    "Device tests (API 36)": ("36", 36, 4096),
    "Device tests (API 36 16 KB)": ("36-16k", 36, 16384),
    "Device tests (API 36 tablet)": ("36-tablet", 36, 4096),
}
JOBS = {BUILD, *LANES}
BUILD_STEPS = {"Upload source provenance", "Run JVM unit tests and compile instrumentation", "Static analysis",
               "Assemble debug APK", "Assemble release bundle", "Check packaged artifact integrity and native alignment"}
DEVICE_STEPS = {"Run instrumentation tests", "Verify complete device coverage and publish evidence summary",
                "Upload device test results"}
INVALID = (ValueError, OSError, TypeError, KeyError, AttributeError, OverflowError, RuntimeError, EOFError,
           zipfile.BadZipFile, tarfile.TarError, ParseError, zlib.error)


def positive(value) -> bool:
    return type(value) is int and value > 0


def listing(path: Path, field: str) -> list[dict]:
    page = load_object(path)
    rows = page.get(field)
    require(isinstance(rows, list) and all(isinstance(row, dict) for row in rows)
            and type(page.get("total_count")) is int and page["total_count"] == len(rows),
            f"Incomplete or invalid {field} list in {path}")
    return rows


def history(root: Path, branch: str, revision: str, excluded: list[str]) -> list[dict]:
    require(branch.strip() and re.fullmatch("[0-9a-f]{40}", revision), "Specify a branch and full lowercase commit SHA")
    runs = listing(root / "runs.json", "workflow_runs")
    require(runs, "No Android CI runs for this branch and revision")
    attempts, run_ids, job_ids = [], set(), set()
    for run in runs:
        run_id, last = run["id"], run["run_attempt"]
        url = f"https://github.com/{REPOSITORY}/actions/runs/{run_id}"
        require(positive(run_id) and run_id not in run_ids and positive(last) and run["html_url"] == url
                and run["path"] == ".github/workflows/android-ci.yml"
                and run["head_branch"] == branch and run["head_sha"] == revision
                and run["repository"]["full_name"] == REPOSITORY, f"Duplicate or unrelated run {run_id}")
        run_ids.add(run_id)
        if run["event"] == "pull_request":
            excluded.append(url)
            continue
        require(run["event"] in ("push", "workflow_dispatch") and run["head_repository"]["full_name"] == REPOSITORY,
                f"Unsupported event or unrelated run {run_id}")
        require(run["status"] == "completed", f"Run {run_id} has not finished")
        directory = root / str(run_id)
        require(not directory.is_symlink(), f"Linked run directory {run_id}")
        artifacts = listing(directory / "artifacts.json", "artifacts")
        previous, prior_start = {}, None
        for number in range(1, last + 1):
            rows = listing(directory / f"jobs-{number}.json", "jobs")
            names = {job["name"] for job in rows}
            require(rows and len(rows) == len(names), f"Missing or duplicate jobs for run {run_id} attempt {number}")
            fresh, carried = {}, []
            green = all(job["status"] == "completed" and job["conclusion"] == "success" for job in rows)
            if number == last:
                green &= run["conclusion"] == "success"
            for job in rows:
                name, job_id = job["name"], job["id"]
                require(positive(job_id) and job_id not in job_ids and job["run_id"] == run_id and job["status"] == "completed"
                        and positive(job["run_attempt"]) and job["run_attempt"] == number
                        and job["head_sha"] == revision and job["head_branch"] == branch
                        and job["workflow_name"] == "Android CI" and (name in JOBS or job["conclusion"] == "skipped"),
                        f"Unexpected, duplicated or mismatched job {job_id} in {run_id} attempt {number}")
                job_ids.add(job_id)
                # GitHub reissues IDs and updates run_attempt even for jobs it did not rerun.
                created = utc_date(job["created_at"])
                if job["started_at"] and utc_date(job["started_at"]) < created:
                    old = previous.get(name)
                    require(old and all(job[key] == old[key] for key in ("started_at", "completed_at", "conclusion")),
                            f"Job {job_id} predates creation without a matching earlier execution")
                    carried.append(name)
                    continue
                if job["conclusion"] == "success":
                    require(created <= utc_date(job["started_at"]) < utc_date(job["completed_at"]),
                            f"Invalid job execution times for {job_id}")
                fresh[name] = job
            require(fresh and (not green or names == JOBS or (number > 1 and names == {PRIMARY})),
                    f"Incomplete job inventory in {run_id} attempt {number}")
            previous.update(fresh)
            started = min(utc_date(job["created_at"]) for job in fresh.values())
            require(prior_start is None or prior_start < started, f"Invalid attempt order for run {run_id}")
            prior_start = started
            attempts.append(dict(runId=run_id, attempt=number, url=f"{url}/attempts/{number}",
                                 started=started, green=green, fresh=fresh, carried=sorted(carried), artifacts=artifacts))
    require(attempts, "PR heads cannot verify the checked-out merge revision. Supply push or dispatch runs")
    attempts.sort(key=lambda item: item["started"])
    for before, after in zip(attempts, attempts[1:]):
        require(before["started"] < after["started"], "Ambiguous workflow attempt order")
    return attempts


def unique_entry(archive: zipfile.ZipFile, suffix: str, limit: int) -> zipfile.ZipInfo:
    entries = [item for item in archive.infolist() if ("/" + item.filename).endswith("/" + suffix)]
    require(len(entries) == 1 and 0 < entries[0].file_size <= limit, f"Missing, duplicate or oversized {suffix}")
    return entries[0]


def declared_tests(archive: zipfile.ZipFile, revision: str) -> set[str]:
    require(archive.read(unique_entry(archive, "REVISION.txt", 128)).decode("ascii").strip() == revision,
            "Checked-out source revision mismatch")
    entry = unique_entry(archive, "artflow-source.tar.gz", 256 * 1024 * 1024)
    # Copy only plain Kotlin bytes into generated filenames. Never extract provider paths.
    with TemporaryDirectory() as directory, archive.open(entry) as data, tarfile.open(fileobj=data, mode="r|gz") as source:
        require(source.pax_headers.get("comment") == revision, "Git archive revision mismatch")
        total = 0
        for index, item in enumerate(source):
            require(source.offset <= 512 * 1024 * 1024, "Oversized Git source archive")
            if item.name.startswith("app/src/androidTest/java/") and item.name.endswith(".kt"):
                total += item.size
                require(item.isfile() and total <= 32 * 1024 * 1024, "Invalid device test source archive")
                (Path(directory) / f"{index}.kt").write_bytes(source.extractfile(item).read())
        return source_inventory(Path(directory))


def stage_results(archive: zipfile.ZipFile, root: Path, prefix: str, include_logs=False):
    total = 0
    for index, entry in enumerate(archive.infolist()):
        if prefix not in "/" + entry.filename:
            continue
        name = PurePosixPath(entry.filename).name
        if name.startswith("TEST-") and name.endswith(".xml"):
            name = f"TEST-{index}.xml"
        elif not include_logs or not re.fullmatch(r"logcat-[\w.$-]+\.txt", name):
            continue
        total += entry.file_size
        require(total <= 256 * 1024 * 1024, "Oversized test results")
        # Preserve per-case log names for the existing crash classifier, including any duplicates.
        target = root / str(index) / name
        target.parent.mkdir()
        target.write_bytes(archive.read(entry))


def check_invocations(archive: zipfile.ZipFile, tokens: set[str], api: int, pages: int) -> list[dict]:
    receipts = "artflow-device/instrumentation-attempts/"
    files = [name for name in archive.namelist() if f"/{receipts}" in "/" + name and not name.endswith("/")]
    require(len(files) in (2, 4), "Missing or unexpected instrumentation receipts")
    invocations = []
    for index in range(1, len(files) // 2 + 1):
        prefix = f"{receipts}attempt-{index}"
        token = archive.read(unique_entry(archive, prefix + "-token.txt", 64)).decode("ascii").strip()
        status = archive.read(unique_entry(archive, prefix + "-exit-code.txt", 8)).decode("ascii").strip()
        require(TOKEN_PATTERN.fullmatch(token) and token not in tokens, "Missing or reused instrumentation token")
        require(re.fullmatch(r"0|[1-9][0-9]{0,2}", status) and int(status) <= 255, "Invalid instrumentation exit code")
        tokens.add(token)
        invocations.append(dict(attempt=index, attemptToken=token, instrumentationStatus=int(status)))
    retry = "/artflow-device/android15-framework-retry/"
    if len(invocations) == 2:
        require((api, pages) == (35, 16384) and invocations[0]["instrumentationStatus"] != 0, "Undeclared recovery")
        unique_entry(archive, "artflow-device/android15-framework-retry/first-attempt-logcat.txt", 256 * 1024 * 1024)
        with TemporaryDirectory() as directory:
            stage_results(archive, Path(directory), retry + "first-attempt-results/", include_logs=True)
            require(is_retryable(Path(directory)), "Original failure does not authorize framework recovery")
    else:
        require(not any(retry in "/" + name for name in archive.namelist()), "Recovery files without two invocations")
    return invocations


def check_device(archive: zipfile.ZipFile, revision: str, expected: set[str], api: int, pages: int, calls: list) -> dict:
    with TemporaryDirectory() as directory:
        root = Path(directory)
        summary = root / "verification.json"
        summary.write_bytes(archive.read(unique_entry(archive, "artflow-device/verification.json", 4 * 1024 * 1024)))
        report = load_object(summary)
        stage_results(archive, root, "/androidTest-results/connected/debug/")
        results = read_results(root)
    problems, skips = evaluate(expected, results, api)
    require(not problems, f"Connected device XML disagrees with source: {problems[:3]}")
    runtime = report["runtime"]
    require(type(report["schemaVersion"]) is int and report["schemaVersion"] == 1
            and report["revision"] == revision and report["problems"] == []
            and report["expectedApi"] == api and report["expectedPageSize"] == pages
            and runtime["sdk"] == str(api) and runtime["pageSize"] == str(pages) and runtime["fingerprint"] and runtime["abis"]
            and report["minifiedLaunch"] is True and report["expectedTests"] == len(expected)
            and all(positive(count) for count in report["counts"].values())
            and report["counts"] == dict(Counter(results.values())) and report["skips"] == skips,
            "Device summary, runtime or test coverage mismatch")
    provenance = report["apkProvenance"]
    require(provenance["frameworkRecovery"] is (len(calls) == 2) and provenance["firstInvocationPassed"] is (len(calls) == 1)
            and calls[-1]["instrumentationStatus"] == 0 and len(provenance["attempts"]) == len(calls)
            and all(type(receipt["instrumentationStatus"]) is int and positive(receipt["attempt"])
                    and all(receipt[key] == value for key, value in call.items()) for receipt, call in zip(provenance["attempts"], calls)),
            "Device summary does not match the original invocation receipts")
    for receipt in provenance["attempts"]:
        packages = receipt["packages"]
        require(set(packages) == set(PACKAGES) and all(positive(item["sizeBytes"]) and re.fullmatch("[a-f0-9]{64}", item["sha256"])
                                                       for item in packages.values()), "Incomplete installed APK identities")
    return report["counts"]


def retained_zip(root: Path, row: dict, job: dict, name: str, ids: set[int], record: dict) -> Path:
    start, end = utc_date(job["started_at"]), utc_date(job["completed_at"])
    hits = [entry for entry in row["artifacts"] if entry["name"] == name and start <= utc_date(entry["created_at"]) <= end]
    require(len(hits) == 1, f"Expected one fresh {name} artifact, found {len(hits)}")
    metadata = hits[0]
    artifact_id = metadata["id"]
    owner = metadata["workflow_run"]
    require(positive(artifact_id) and artifact_id not in ids and owner["id"] == row["runId"]
            and owner["head_sha"] == job["head_sha"], "Wrong or reused provider artifact")
    ids.add(artifact_id)
    path = root / str(row["runId"]) / f"{artifact_id}.zip"
    measured = file_record(path)
    require(metadata["digest"] == "sha256:" + measured["sha256"] and metadata["size_in_bytes"] == measured["sizeBytes"],
            f"Provider digest or size mismatch for artifact {artifact_id}")
    record.update(artifactId=artifact_id, sha256=measured["sha256"])
    return path


def assess(root: Path, branch: str, revision: str) -> dict:
    problems, records, recoveries = [], [], []
    report = dict(schemaVersion=1, repository=REPOSITORY, branch=branch, revision=revision,
                  scope="Android CI repeatability only" if branch == "main" else "Branch engineering assessment only",
                  attempts=records, excludedPullRequests=[], frameworkRecoveries=recoveries, problems=problems,
                  repeatabilityVerified=False, mainRepeatabilityVerified=False, releaseApproved=False)
    try:
        rows = history(root, branch, revision, report["excludedPullRequests"])
    except INVALID as error:
        problems.append(f"Invalid workflow history: {error}")
        return report
    matrices = streak = primary = 0
    ids, tokens, inventories = set(), set(), {}
    for row in rows:
        run_id, fresh = row["runId"], row["fresh"]
        jobs = {}
        record = dict(url=row["url"], allJobsGreen=row["green"], newJobs=jobs, carriedJobs=row["carried"])
        records.append(record)
        for name in sorted(fresh, key=lambda key: (key != BUILD, key)):
            job = fresh[name]
            result = jobs[name] = dict(jobId=job["id"], conclusion=job["conclusion"])
            passed = job["conclusion"] == "success"
            if name in LANES:
                result["frameworkRecovery"] = None
            try:
                if passed:
                    successful = {step["name"] for step in job["steps"]
                                  if step["status"] == "completed" and step["conclusion"] == "success"}
                    missing = (BUILD_STEPS if name == BUILD else DEVICE_STEPS) - successful
                    require(not missing, f"Missing successful steps: {sorted(missing)}")
                elif name == BUILD or not any(step["name"] == "Run instrumentation tests"
                                              and step["conclusion"] != "skipped" for step in job["steps"]):
                    continue
                artifact = "artflow-source" if name == BUILD else f"device-test-results-api-{LANES[name][0]}"
                with zipfile.ZipFile(retained_zip(root, row, job, artifact, ids, result)) as archive:
                    if name == BUILD:
                        inventory = declared_tests(archive, revision)
                        require(not inventories or inventory == next(iter(inventories.values())), "Source test inventory changed")
                        inventories[run_id] = inventory
                        result["declaredTests"] = len(inventory)
                    else:
                        _, api, pages = LANES[name]
                        calls = check_invocations(archive, tokens, api, pages)
                        result.update(invocations=calls, frameworkRecovery=len(calls) == 2)
                        if len(calls) == 2:
                            recoveries.append(job["id"])
                        if passed:
                            require(run_id in inventories, "Missing retained source for this run")
                            result["counts"] = check_device(archive, revision, inventories[run_id], api, pages, calls)
            except INVALID as error:
                problems.append(f"Run {run_id} attempt {row['attempt']}, {name}: {error}")
        # Count consecutive complete matrices. A later green single-lane rerun preserves an
        # established pair, but cannot bridge two non-consecutive full attempts.
        if not row["green"]:
            matrices = streak = primary = 0
        else:
            streak = streak + 1 if fresh.keys() == JOBS else 0
            matrices = max(matrices, streak)
            if PRIMARY in fresh:
                primary += 1
    report.update(greenMatrices=matrices, greenPrimaryExecutions=primary)
    if matrices < 2:
        problems.append("Need two consecutive fresh, green eight-job attempts")
    if primary < 3:
        problems.append("Need three consecutive green primary API 35 / 16 KB executions")
    report.update(repeatabilityVerified=not problems, mainRepeatabilityVerified=not problems and branch == "main")
    return report


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--evidence", type=Path, required=True)
    parser.add_argument("--revision", required=True)
    parser.add_argument("--branch", default="main")
    args = parser.parse_args()
    report = assess(args.evidence, args.branch, args.revision)
    print(json.dumps(report, indent=2))
    return int(not report["repeatabilityVerified"])


if __name__ == "__main__":
    raise SystemExit(main())
