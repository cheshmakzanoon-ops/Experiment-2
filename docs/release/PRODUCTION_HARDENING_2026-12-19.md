# ArtFlow engineering handoff · 19 December 2026

**Hold public release.** [Draft PR #50](https://github.com/cheshmakzanoon-ops/Experiment-2/pull/50)
contains the work on `codex/artflow-release-hardening`. The base was `80a57c50`.
The last implementation commit was
[`384e3f2c`](https://github.com/cheshmakzanoon-ops/Experiment-2/commit/384e3f2cd7e86d1e43e5b1f4e94da045b5825905).
The handoff commit changes documentation only. Development stopped before final qualification.
No merge, publisher signing, store submission or rollout took place.

The application remains `com.artflow.studio` version 1.1.1, code 4, minimum API 26, target API 36.
The Room schema, artwork format v8, dependency versions, CI workflows and static analysis baselines
are unchanged. Six workstreams covered gallery, input and accessibility, photo import, animation,
export and release verification. Integration also covered storage, recovery, rendering and memory.

## Changes to review

| Area | What changed | Useful starting points |
| --- | --- | --- |
| Recovery and saves | Save an autosave as a verified separate artwork. Keep it protected on deferral. Show retry feedback. Block the blank placeholder from overwriting or exporting an unreadable original. Serialize reopen against saves and retire old previews at commit. | `CanvasRecoveryController`, `CanvasRepositoryImpl`, `ProjectStorage`, `RecoveryPlaceholderTest` |
| Editing and memory | Move saved selections with crop, resize, rotation and flip. Preserve selection history and reject stale background edits. Bound tile caching and physical paint growth. Fix lighting across tile edges. Preserve the original shape when a drag cannot safely reserve redo history. | `PhysicalRasterAdmission`, `PreviewCache`, `PhysicalGrowthBudgetTest`, `LayerParameterGestureTest` |
| Gallery and input | Validate dimensions, DPI and memory before creation. Restrict bulk actions to visible items. Ask before sharing a partial selection. Keep incoming files queued. Improve keyboard, short-window, slider and color controls. Report rejected strokes. | `GalleryShare`, `GalleryImportQueue`, `RecoveryDialog`, `ArtFlowCanvasView`, `StudioChrome` |
| Import and privacy | Preserve thin and translucent photo details during resizing. Reject mismatched physical paint dimensions during both native import paths and remove incomplete destinations. Release reference-image access after its last use. Align backup and reference disclosures. | `PhotoResampling`, `PhysicalAssetCompletenessTest`, `ReferenceImages`, [privacy policy](../privacy-policy.md) |
| Export and time-lapse | Pin the requested file or project snapshot across picker and permission prompts. Allow retries after storage failures. Stream animation encoding, fix GIF end codes and loop overrides, preserve PNG profile and DPI, and fit rotated time-lapse frames without stretching. Convert P3 recording pixels after downscaling off the UI thread. | `CanvasExportController`, `ArtworkExporter`, `ApngEncoder`, `GifEncoder`, `TimelapseRecorder` |
| Release preparation | Updated the [listing](../play-listing.md), store icon encoding and in-app help. Added checks for Play asset requirements and an [offline Android CI history verifier](../verification/android-ci-history.md) that distinguishes reruns from carried-forward jobs. | `tools/test_play_listing.py`, `.github/scripts/verify_android_ci_history.py` |

## Evidence at the stop point

On `384e3f2c`, the [Android CI build job](https://github.com/cheshmakzanoon-ops/Experiment-2/actions/runs/50541258102/job/155949409713)
passed JVM tests and instrumentation compilation, workflow and dependency checks, the missing-signing-input
guard and the reference fixtures. Static analysis was running when the handoff began. Build completion
and the seven device jobs were unconfirmed. The retained source archive matched all 1,412 Git entries,
including executable modes. The inventory retained all 417 original device tests and added 30, for
447 methods across 107 classes. The optimized selection contains 72 methods. Inventory counts describe
what should run.

Check the final status of these branch runs and the current PR checks separately. A documentation
commit changes the revision and GitHub can start fresh PR checks against a synthetic merge.

| Workflow on `384e3f2c` | Status when handoff began |
| --- | --- |
| [Android CI](https://github.com/cheshmakzanoon-ops/Experiment-2/actions/runs/50541258102) | In progress. Repeated full passes and the third primary API 35 run remain outstanding. |
| [Optimized API 36](https://github.com/cheshmakzanoon-ops/Experiment-2/actions/runs/50542161779) | In progress |
| [Ordinary release APK UI](https://github.com/cheshmakzanoon-ops/Experiment-2/actions/runs/50541261455) | In progress |
| [Installed upgrade](https://github.com/cheshmakzanoon-ops/Experiment-2/actions/runs/50542288733) | In progress |

### Reproductions and independent checks

- Saving after a failed open and recovery copy previously replaced a four-layer document with a blank
  one and removed the original files. The corrected run refused the save and kept all four readable.
- A forced gallery database error previously stranded export in Running. The regression now verifies
  that the old file survives and an immediate retry succeeds in the same editor.
- The last implementation change restored gesture cancellation even when undo history is empty.
  All 22 focused history and physical paint tests passed with that fix. Other focused runs during
  development passed 41 export and time-lapse tests, 12 gallery-sharing tests, 15 PNG and color tests,
  and seven physical asset tests. These groups overlap the full suite.
- A local synthetic encoder check used Pillow and FFmpeg to inspect 12 GIF and animated PNG outputs,
  262 frames and 38,560,222 pixels. It covered Display P3, resolution, delays and extreme aspect ratios.
  Transparent GIF pixels can have different hidden RGB values. The 48 MiB heap check covered the encoder
  harness only. Rendered source frames still consume memory in the app.

### Earlier revision and failures

On `5c92603f`, [optimized instrumentation](https://github.com/cheshmakzanoon-ops/Experiment-2/actions/runs/50540600149),
the [ordinary release UI workflow](https://github.com/cheshmakzanoon-ops/Experiment-2/actions/runs/50540291607)
and the [installed upgrade](https://github.com/cheshmakzanoon-ops/Experiment-2/actions/runs/50541024922)
passed. Independent decoding matched all 4,096 exported pixels across process death, including 801 ink
pixels. The upgrade used a rebuilt historical app from `ca9ce535` and disposable test signing.
All 11 captured files matched across installation before launch. SQLite integrity checks passed
before and after migration from Room v1 to v2. The recovered artwork was edited and saved, and
its pixel digest survived a fresh process.

The [same revision's JVM run](https://github.com/cheshmakzanoon-ops/Experiment-2/actions/runs/50540284537)
had one failure in 2,967 tests. `LayerParameterGestureTest` caught the undo regression fixed in
`384e3f2c`. Earlier runs exposed a heap-dependent JSON fixture, a missing Compose test opt-in and an
outdated APNG profile expectation. Those were corrected. Some runner builds failed to resolve the
pinned Hilt plugin and succeeded on fresh runs without changing dependencies. Several earlier jobs
were superseded during integration.

One local build overlapped source edits. It failed on stale generated resources, formatting and five
debug lint indentation diagnostics with mismatched source offsets. A later local release lint report
had zero errors and 153 warnings. The full local repeat was stopped at handoff. Use the clean hosted
results for each revision before accepting the build.

## Remaining work in order

1. **Finish engineering review.** Inspect [PR checks](https://github.com/cheshmakzanoon-ops/Experiment-2/pull/50/checks),
   review the changes and resolve any failed build, static analysis or device jobs. A new commit
   needs fresh evidence. Review the lint warnings without expanding baselines.
2. **Qualify the exact release revision.** Follow [release sign-off](RELEASE_SIGNOFF.md) and
   [CI history verification](../verification/android-ci-history.md) on the final main SHA.
   Require two consecutive full eight-job passes and three consecutive primary API 35 / 16 KB
   passes. Record framework recoveries separately. Run optimized, ordinary release UI and installed
   upgrade qualification too. Preserve original archives, run metadata, mappings, SBOM and diagnostic
   evidence before the 14-day retention period expires. The local scheduler for repeats was stopped.
3. **Validate real devices.** Run the [physical campaign](../verification/physical-device-qualification.md)
   on low-memory Android 8, Android 15 and 16 phones, a pen tablet and ARM64 16 KB hardware. Check
   pressure, tilt, long sessions, process death, low storage, keyboard and TalkBack, legacy gallery
   permissions, revoked image access, hardware MP4 playback and an upgrade with real user assets.
4. **Review compatibility limits.** Large animations may hit source-frame or output limits. A damaged
   or dimension-mismatched legacy physical paint file needs a valid saved copy. Older orphaned
   reference grants are not swept. Open and save a recovery copy to regenerate its gallery preview.
5. **Complete publisher work.** Confirm brand and application ownership, unused increasing version code,
   private signing and approved certificate fingerprints. Follow the
   [publisher artifact procedure](../verification/publisher-artifact-qualification.md). Verify packaged
   notices, corresponding GPL source delivery and third-party attribution. Confirm publisher contact,
   host the public privacy policy, complete Play disclosures and rating, capture real signed-build
   phone and tablet screenshots, review prelaunch results and plan a staged rollout.
