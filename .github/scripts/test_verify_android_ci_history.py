import copy
from datetime import datetime, timedelta, timezone
import hashlib
import io
import json
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import unittest
import zipfile

from summarize_device_results import API_LIMITED_TESTS
import verify_android_ci_history as ci


REVISION = "a" * 40
REPEAT = "Device tests (API 35 independent 16 KB repeat)"
SUMMARY = "_temp/artflow-device/verification.json"
XML = "workspace/app/build/outputs/androidTest-results/connected/debug/pixel/TEST-connected.xml"
METHOD, (_, REASON) = next(iter(API_LIMITED_TESTS.items()))
CLASS, TEST = METHOD.split("#")


def source_files(revision=REVISION):
    data = io.BytesIO()
    with tarfile.open(fileobj=data, mode="w:gz", pax_headers={"comment": revision}) as archive:
        package, name = CLASS.rsplit(".", 1)
        text = f"package {package}\nclass {name} {{\n@Test fun {TEST}() {{}}\n@Test fun draw() {{}}\n}}".encode()
        entry = tarfile.TarInfo(f"app/src/androidTest/java/{name}.kt")
        entry.size = len(text)
        archive.addfile(entry, io.BytesIO(text))
    return {"artflow-source.tar.gz": data.getvalue(), "REVISION.txt": REVISION + "\n"}


def device_files(job_id, api, pages, recovery):
    files, calls = {}, []
    for number, status in enumerate([37, 0] if recovery else [0], start=1):
        token = f"00000000-0000-4000-8000-{job_id * 10 + number:012d}"
        prefix = f"_temp/artflow-device/instrumentation-attempts/attempt-{number}"
        files[prefix + "-token.txt"] = token + "\n"
        files[prefix + "-exit-code.txt"] = f"{status}\n"
        packages = {f"com.artflow.studio{suffix}": {"sha256": "1" * 64, "sizeBytes": 100}
                    for suffix in ("", ".test")}
        calls.append(dict(attempt=number, attemptToken=token, instrumentationStatus=status, packages=packages))
    if recovery:
        prefix = "_temp/artflow-device/android15-framework-retry/"
        failure = ("java.lang.NullPointerException\nat java.lang.ref.ReferenceQueue.enqueuePending(...)\n"
                   "at java.lang.Daemons$ReferenceQueueDaemon.runInternal(...)")
        files[prefix + "first-attempt-results/TEST-original.xml"] = (
            f'<testsuite><testcase classname="{CLASS}" name="draw"><failure>{failure}</failure></testcase></testsuite>')
        log = f"11-19 12:00:00.000 101 102 I TestRunner: started: draw({CLASS})\n"
        for line in ("FATAL EXCEPTION: ReferenceQueueDaemon\nProcess: com.artflow.studio, PID: 101\n" + failure).splitlines():
            log += f"11-19 12:00:00.100 101 110 E AndroidRuntime: {line}\n"
        files[prefix + f"first-attempt-results/logcat-{CLASS}-draw.txt"] = log
        files[prefix + "first-attempt-logcat.txt"] = log
    counts = {"passed": 1, "skipped": 1} if api == 26 else {"passed": 2}
    skips = [{"test": METHOD, "reason": REASON}] if api == 26 else []
    files[XML] = (f'<testsuite><testcase classname="{CLASS}" name="draw"/>'
                  f'<testcase classname="{CLASS}" name="{TEST}">{"<skipped/>" if skips else ""}</testcase></testsuite>')
    files[SUMMARY] = json.dumps(dict(schemaVersion=1, revision=REVISION, expectedApi=api, expectedPageSize=pages,
                                     runtime=dict(sdk=str(api), pageSize=str(pages), abis="x86_64", fingerprint="fixture"),
                                     expectedTests=2, problems=[], minifiedLaunch=True, counts=counts, skips=skips,
                                     apkProvenance=dict(frameworkRecovery=recovery,
                                                        firstInvocationPassed=not recovery, attempts=calls)))
    return files


class HistoryTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.branch = "main"
        self.runs, self.attempts, self.artifacts, self.files = [], [], {}, {}

    def run_history(self, *executions, recovery=None):
        run_id = 101 + len(self.runs)
        owner = {"full_name": ci.REPOSITORY}
        self.runs.append(dict(id=run_id, run_attempt=len(executions), head_sha=REVISION, head_branch=self.branch,
                              repository=owner, head_repository=owner, event="workflow_dispatch",
                              path=".github/workflows/android-ci.yml", conclusion="success", status="completed",
                              html_url=f"https://github.com/{ci.REPOSITORY}/actions/runs/{run_id}"))
        directory = self.root / str(run_id)
        directory.mkdir()
        self.artifacts[run_id] = []
        previous = {}
        for attempt, fresh in enumerate(executions, 1):
            base = datetime(2026, 1, 1, tzinfo=timezone.utc) + timedelta(hours=len(self.attempts))
            jobs = {}
            for index, name in enumerate(sorted(ci.JOBS)):
                # A carried-forward job gets a new ID and attempt, retaining the old execution times.
                job_id = 1000 + 10 * len(self.attempts) + index
                if name in fresh:
                    steps = ci.BUILD_STEPS if name == ci.BUILD else ci.DEVICE_STEPS
                    job = dict(name=name, workflow_name="Android CI", run_id=run_id, head_sha=REVISION, head_branch=self.branch,
                               status="completed", conclusion="success", started_at=(base + timedelta(seconds=1)).isoformat(),
                               completed_at=(base + timedelta(minutes=10)).isoformat(),
                               steps=[dict(name=step, status="completed", conclusion="success") for step in sorted(steps)])
                    if name == ci.BUILD:
                        artifact_name, files = "artflow-source", source_files()
                    else:
                        suffix, api, pages = ci.LANES[name]
                        artifact_name = f"device-test-results-api-{suffix}"
                        files = device_files(job_id, api, pages, recovery == (attempt, name))
                    self.artifacts[run_id].append(dict(id=job_id, name=artifact_name, workflow_run=dict(id=run_id, head_sha=REVISION),
                                                       created_at=(base + timedelta(minutes=8)).isoformat()))
                    self.files[job_id] = files
                else:
                    job = copy.deepcopy(previous[name])
                job.update(id=job_id, run_attempt=attempt, created_at=base.isoformat())
                jobs[name] = job
            self.attempts.append(jobs)
            previous = jobs

    def retain(self):
        def listing(path, key, rows):
            path.write_text(json.dumps({"total_count": len(rows), key: rows}))
        listing(self.root / "runs.json", "workflow_runs", self.runs)
        for attempt in self.attempts:
            job = attempt[ci.BUILD]
            listing(self.root / str(job["run_id"]) / f"jobs-{job['run_attempt']}.json", "jobs", list(attempt.values()))
        for run_id, artifacts in self.artifacts.items():
            directory = self.root / str(run_id)
            for metadata in artifacts:
                path = directory / f"{metadata['id']}.zip"
                with zipfile.ZipFile(path, "w") as archive:
                    for name, content in self.files[metadata["id"]].items():
                        archive.writestr(name, content)
                metadata["size_in_bytes"] = path.stat().st_size
                metadata["digest"] = "sha256:" + hashlib.sha256(path.read_bytes()).hexdigest()
            listing(directory / "artifacts.json", "artifacts", artifacts)

    def assess(self):
        self.retain()
        return ci.assess(self.root, self.branch, REVISION)

    def reject(self, reason):
        report = self.assess()
        self.assertFalse(report["repeatabilityVerified"])
        self.assertFalse(report["mainRepeatabilityVerified"])
        self.assertIn(reason, "\n".join(report["problems"]))

    def test_specific_attempt_endpoint_reissues_carried_jobs_with_fresh_ids(self):
        self.run_history(ci.JOBS, ci.JOBS, {ci.PRIMARY})
        report = self.assess()
        self.assertTrue(report["mainRepeatabilityVerified"], report["problems"])
        self.assertFalse(report["releaseApproved"])
        self.assertEqual([8, 8, 1], [len(entry["newJobs"]) for entry in report["attempts"]])
        self.assertEqual(7, len(report["attempts"][2]["carriedJobs"]))
        self.assertEqual((2, 3), (report["greenMatrices"], report["greenPrimaryExecutions"]))
        self.assertEqual([], report["frameworkRecoveries"])

    def test_carried_jobs_cannot_supply_a_second_matrix(self):
        self.run_history(ci.JOBS, {ci.PRIMARY}, {ci.PRIMARY})
        self.reject("two consecutive")

    def test_independent_repeat_never_counts_as_the_primary(self):
        self.run_history(ci.JOBS, ci.JOBS, {REPEAT})
        self.reject("three consecutive")

    def test_partial_attempt_cannot_bridge_nonconsecutive_matrices(self):
        self.run_history(ci.JOBS, {ci.PRIMARY}, ci.JOBS)
        self.reject("two consecutive")

    def test_late_failure_invalidates_a_previously_passing_streak(self):
        self.run_history(ci.JOBS, ci.JOBS, ci.JOBS, {ci.PRIMARY})
        self.attempts[-1][ci.PRIMARY]["conclusion"] = "failure"
        self.reject("three consecutive")

    def test_earlier_failed_attempt_preserved_and_ordered_across_distinct_runs(self):
        self.run_history(ci.JOBS)
        self.attempts[0][REPEAT]["conclusion"] = "failure"
        self.runs[0]["conclusion"] = "failure"
        self.run_history(ci.JOBS)
        self.run_history(ci.JOBS, {ci.PRIMARY})
        self.runs.reverse()
        report = self.assess()
        self.assertTrue(report["repeatabilityVerified"], report["problems"])
        self.assertEqual([False, True, True, True], [row["allJobsGreen"] for row in report["attempts"]])

    def test_branch_only_diagnostic_cannot_approve_main(self):
        self.branch = "codex/candidate"
        self.run_history(ci.JOBS, ci.JOBS, ci.JOBS)
        report = self.assess()
        self.assertTrue(report["repeatabilityVerified"], report["problems"])
        self.assertFalse(report["mainRepeatabilityVerified"])
        self.assertFalse(ci.assess(self.root, "main", REVISION)["repeatabilityVerified"])

    def test_framework_recovery_is_disclosed_and_never_an_extra_lane_execution(self):
        self.run_history(ci.JOBS, ci.JOBS, {ci.PRIMARY}, recovery=(2, ci.PRIMARY))
        report = self.assess()
        self.assertTrue(report["repeatabilityVerified"], report["problems"])
        self.assertEqual(3, report["greenPrimaryExecutions"])
        self.assertEqual([self.attempts[1][ci.PRIMARY]["id"]], report["frameworkRecoveries"])
        calls = report["attempts"][1]["newJobs"][ci.PRIMARY]["invocations"]
        self.assertEqual([37, 0], [call["instrumentationStatus"] for call in calls])

    def test_disallowed_recovery_fails(self):
        lane = "Device tests (API 36)"
        self.run_history(ci.JOBS, ci.JOBS, {ci.PRIMARY}, recovery=(1, lane))
        self.reject("Undeclared recovery")

    def test_recovery_without_first_diagnostics_fails(self):
        self.run_history(ci.JOBS, ci.JOBS, {ci.PRIMARY}, recovery=(3, ci.PRIMARY))
        self.files[self.attempts[2][ci.PRIMARY]["id"]].pop("_temp/artflow-device/android15-framework-retry/first-attempt-logcat.txt")
        self.reject("first-attempt-logcat.txt")

    def test_app_assertion_cannot_be_relabelled_as_framework_recovery(self):
        self.run_history(ci.JOBS, ci.JOBS, {ci.PRIMARY}, recovery=(3, ci.PRIMARY))
        files = self.files[self.attempts[2][ci.PRIMARY]["id"]]
        path = "_temp/artflow-device/android15-framework-retry/first-attempt-results/TEST-original.xml"
        files[path] = files[path].replace("java.lang.NullPointerException", "java.lang.AssertionError")
        self.reject("does not authorize")

    def test_stale_invocation_repackaged_under_new_artifact_id(self):
        self.run_history(ci.JOBS, ci.JOBS, {ci.PRIMARY})
        self.files[self.attempts[2][ci.PRIMARY]["id"]] = self.files[self.attempts[1][ci.PRIMARY]["id"]]
        self.reject("reused instrumentation token")

    def test_failed_or_wrong_source_xml_cannot_hide_behind_green_summaries(self):
        self.run_history(ci.JOBS, ci.JOBS, {ci.PRIMARY})
        files = self.files[self.attempts[-1][ci.PRIMARY]["id"]]
        original = files[XML]
        for replacement in ('name="other"/>', 'name="draw"><failure/></testcase>', 'name="draw"><skipped/></testcase>'):
            with self.subTest(case=replacement):
                files[XML] = original.replace('name="draw"/>', replacement)
                self.reject("XML disagrees")

    def test_inconsistent_receipts_and_summary_fail(self):
        self.run_history(ci.JOBS, ci.JOBS, {ci.PRIMARY})
        files = self.files[self.attempts[-1][ci.PRIMARY]["id"]]
        original = json.loads(files[SUMMARY])
        for key, bad in (("revision", "b" * 40), ("expectedPageSize", 4096), ("minifiedLaunch", False),
                         ("problems", ["failure"]), ("expectedTests", 1), ("counts", {"passed": 1})):
            with self.subTest(field=key):
                files[SUMMARY] = json.dumps(dict(original, **{key: bad}))
                self.reject("Device summary")
        original["apkProvenance"]["frameworkRecovery"] = True
        files[SUMMARY] = json.dumps(original)
        self.reject("invocation receipts")

    def test_checkout_marker_and_git_archive_both_required(self):
        self.run_history(ci.JOBS, ci.JOBS, {ci.PRIMARY})
        source = self.files[self.attempts[0][ci.BUILD]["id"]]
        source["REVISION.txt"] = "b" * 40
        self.reject("Checked-out source revision")
        source.update(source_files("b" * 40))
        self.reject("Git archive revision")

    def test_job_identity_steps_and_execution_times_are_checked(self):
        self.run_history(ci.JOBS, ci.JOBS, {ci.PRIMARY})
        job = self.attempts[1][ci.PRIMARY]
        for key, bad in (("name", REPEAT), ("head_sha", "b" * 40), ("run_attempt", 1), ("workflow_name", "Other"),
                         ("steps", []), ("id", self.attempts[0][ci.PRIMARY]["id"]), ("started_at", "2025-01-01T00:00:00Z")):
            with self.subTest(field=key):
                original = job[key]
                job[key] = bad
                self.assertFalse(self.assess()["repeatabilityVerified"])
                job[key] = original

    def test_incomplete_installed_apk_identity_fails(self):
        self.run_history(ci.JOBS, ci.JOBS, {ci.PRIMARY})
        files = self.files[self.attempts[-1][ci.PRIMARY]["id"]]
        report = json.loads(files[SUMMARY])
        report["apkProvenance"]["attempts"][0]["packages"].pop("com.artflow.studio.test")
        files[SUMMARY] = json.dumps(report)
        self.reject("installed APK identities")

    def test_pr_head_cannot_contribute_to_a_candidate_even_at_the_same_sha(self):
        self.run_history(ci.JOBS)
        self.runs[0]["event"] = "pull_request"
        self.reject("PR heads")
        self.run_history(ci.JOBS, ci.JOBS)
        self.reject("three consecutive")
        self.assertEqual([self.runs[0]["html_url"]], self.assess()["excludedPullRequests"])

    def test_wrong_repository_or_other_workflow_rejected(self):
        self.run_history(ci.JOBS, ci.JOBS, {ci.PRIMARY})
        for key, bad in (("head_sha", "b" * 40), ("path", "diagnostic.yml"),
                         ("head_repository", {"full_name": "other/repo"})):
            with self.subTest(field=key):
                original = self.runs[0][key]
                self.runs[0][key] = bad
                self.reject("unrelated run")
                self.runs[0][key] = original

    def test_expired_or_stale_artifact_cannot_verify_a_green_job(self):
        self.run_history(ci.JOBS, ci.JOBS, {ci.PRIMARY})
        item = self.artifacts[101][-1]
        item["created_at"] = "2025-01-01T00:00:00Z"
        self.reject("Expected one fresh")
        self.artifacts[101].clear()
        self.reject("Expected one fresh")

    def test_replaced_zip_fails_provider_digest(self):
        self.run_history(ci.JOBS, ci.JOBS, {ci.PRIMARY})
        self.retain()
        path = self.root / "101" / f"{self.artifacts[101][-1]['id']}.zip"
        path.write_bytes(b"changed")
        self.assertIn("digest or size mismatch", " ".join(ci.assess(self.root, "main", REVISION)["problems"]))

    def test_cli_requires_complete_unfiltered_history_and_emits_machine_readable_failure(self):
        self.run_history(ci.JOBS, ci.JOBS, {ci.PRIMARY})
        self.retain()
        command = [sys.executable, ci.__file__, "--evidence", str(self.root), "--revision", REVISION]
        passed = subprocess.run(command, capture_output=True, text=True, timeout=10)
        self.assertEqual(0, passed.returncode, passed.stdout)
        self.assertEqual(ci.assess(self.root, "main", REVISION), json.loads(passed.stdout))
        (self.root / "101/jobs-2.json").unlink()
        failed = subprocess.run(command, capture_output=True, text=True, timeout=10)
        self.assertEqual(1, failed.returncode)
        self.assertIn("jobs-2.json", json.loads(failed.stdout)["problems"][0])
        (self.root / "runs.json").write_text(json.dumps({"total_count": 2, "workflow_runs": self.runs}))
        self.assertIn("Incomplete", ci.assess(self.root, "main", REVISION)["problems"][0])
