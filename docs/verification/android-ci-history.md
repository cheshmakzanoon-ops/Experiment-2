# Checking repeated Android CI runs

Use the [offline verifier](../../.github/scripts/verify_android_ci_history.py) to review the
Android CI part of [release sign-off](../release/RELEASE_SIGNOFF.md). On the frozen main SHA,
look for **two consecutive full eight-job passes** and **three consecutive passes of the primary
API 35 / 16 KB job**. The [rerun procedure](ci-acceptance-review.md) describes how to obtain
the third execution. The independent API 35 repeat is a separate required lane.

GitHub can assign a new job ID and attempt number to an old result. For example,
[attempt 3 of run 45829415615](https://github.com/cheshmakzanoon-ops/Experiment-2/actions/runs/45829415615/attempts/3)
listed eight successes. Seven jobs had the same execution times as attempt 2 and finished
before their new job rows were created. Only the primary API 35 job ran again. Its job list
alone cannot establish the instrumentation results or disclose framework recoveries.

## Collect the evidence

After the runs finish, use Bash, `gh` with Actions read access, and `jq` from the exact
checkout you want to review. This example downloads original archives by artifact ID while
they are available. Android CI retains them for 14 days. Keep the full directory with your
release evidence, including the original failures. These commands read GitHub without starting
any jobs.

```bash
set -euo pipefail
branch=$(git branch --show-current)
revision=$(git rev-parse HEAD)
actions=repos/cheshmakzanoon-ops/Experiment-2/actions
evidence=$(mktemp -d)
printf 'Evidence directory %s\n' "$evidence"
gh api --method GET "$actions/workflows/android-ci.yml/runs" \
  -f branch="$branch" -f head_sha="$revision" -F per_page=100 > "$evidence/runs.json"

jq -r '.workflow_runs[] | select(.event != "pull_request") | [.id, .run_attempt] | @tsv' "$evidence/runs.json" |
while read -r run last; do
  directory="$evidence/$run"
  mkdir "$directory"
  for ((attempt=1; attempt<=last; attempt++)); do
    gh api "$actions/runs/$run/attempts/$attempt/jobs?per_page=100" > "$directory/jobs-$attempt.json"
  done
  gh api "$actions/runs/$run/artifacts?per_page=100" > "$directory/artifacts.json"
  jq -r '.artifacts[] | select(.name == "artflow-source" or (.name | startswith("device-test-results-api-"))) | .id' \
    "$directory/artifacts.json" |
  while read -r artifact; do
    gh api "$actions/artifacts/$artifact/zip" > "$directory/$artifact.zip"
  done
done
```

Keep the run query free of conclusion filters. The verifier checks each response against
`total_count`. For more than 100 entries, collect all pages and combine their arrays under
the original count. A truncated listing, missing attempt, or unfinished run blocks verification.
PR heads appear in `excludedPullRequests` because Actions may check out a different merge SHA.

## Review the report

The following command runs offline with Python 3.11 or newer. It prints JSON and exits
nonzero for incomplete evidence or an unmet repetition requirement.

```bash
python3 .github/scripts/verify_android_ci_history.py \
  --evidence "$evidence" --branch "$branch" --revision "$revision" | tee "$evidence/repeatability.json"
```

- `greenMatrices` and `greenPrimaryExecutions` describe GitHub job results since the last failed
  attempt. The first count is the longest consecutive full-matrix streak in that period.
  `carriedJobs` never add executions. A later single-lane pass can preserve a completed pair.
- Inspect `problems` even when both job counts reach their targets. Each counted job needs
  fresh evidence. The verifier checks artifact run, revision, creation time, ID, size and
  SHA-256. It matches both source revision markers and derives the exact device inventory
  from the archived Kotlin files. It checks the original connected-test XML, allowed skips,
  measured runtime, minified launch result and reported APK identities.
- `frameworkRecoveries` lists job IDs with a second instrumentation invocation. Each job
  records its original tokens and exit codes. A recovered pass counts once. The existing
  crash classifier must accept its original failure. A null `frameworkRecovery` means the
  verifier could not confirm invocation history for that job.
- `repeatabilityVerified` applies only to the supplied branch and SHA. The branch defaults
  to `main`. A feature branch can never set `mainRepeatabilityVerified` to true.

The verifier relies on complete, trusted REST responses captured at review time. It cannot
discover deleted runs, later executions, or deliberate edits to the retained provider records.
It relies on CI for build and installed-APK measurements. Optimized, ordinary release UI,
installed upgrade, publisher signing, physical hardware and store acceptance remain separate.
The report always leaves `releaseApproved` false.
