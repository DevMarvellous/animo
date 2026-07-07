# Animo — project instructions for Claude

Android 2D frame-by-frame animation app (RoughAnimator-style), native Kotlin +
Jetpack Compose chrome + custom DrawingView. Full plan (11 phases):
`C:\Users\1LUV\.claude\plans\okay-lets-plan-eventual-scone.md`

## STATUS (updated 2026-07-06 — UPDATE THIS SECTION AT EVERY PHASE BOUNDARY)
- **ALL PHASES 0–10 CODED (committed locally, NEVER compiled — zero builds).**
  - Phases 0–4: pipeline, browser, canvas, brushes/color/undo, layers
    (see git history; Phase 4 details in the plan file).
  - Phase 5: timeline — EditorSession is multi-frame (selectFrame flushes +
    reloads slots; cels lazily allocated on FIRST STROKE via ensureOwnCel
    copy-on-write: duplicateFrame SHARES celIds, first edit splits with an
    immediate cel-file copy + structural undo entry). Frame ops: add/dup/
    delete/reorder/exposure(1..99). Stroke undo entries carry frameId;
    undo/redo auto-switch frames (peekUndo/peekRedo); duplicate/delete DROP
    that frame's stroke entries (dropFrameStrokes) — old undos must never
    mutate now-shared cels. TimelinePanel: LazyRow thumbnails (per-frame
    version cache in session), long-press drag reorder, right-edge exposure
    drag handle, onion controls, waveform strips. Onion skins: half-res
    tinted silhouettes (prev red / next green, SRC_IN) baked from disk.
    Playback: PlaybackController (Choreographer, RGB_565 canvas-res LRU
    40MB, single background producer). Multi-select frames DONE (☑ button →
    tap-to-select mode; batch duplicateFrames/deleteFrames = ONE structural
    undo entry each). mergeDown merges EVERY frame (memoized per cel pair).
  - Phase 6 (partial): ON_STOP saveAsync, onTrimMemory → session.trimCaches;
    crash recovery = atomic writes + orphan GC. journal.json and bitmap
    pools SKIPPED (debt — revisit only if the phone soak test fails).
  - Phase 7: GIF + PNG-sequence exports (Exporters.kt). GifEncoder.kt = own
    GIF89a writer: fixed 6×7×6 global palette + Floyd–Steinberg + LZW
    (deliberate NeuQuant swap: faster, smaller, fine for line art). SAF
    pickers; in-app progress dialog (foreground service SKIPPED — debt;
    the user must keep the app open during export).
  - Phase 8+10: Mp4Exporter — H.264 via createInputSurface +
    lockHardwareCanvas, video pts REWRITTEN to N*1e6/fps (surface
    timestamps are wall-clock garbage), optional AAC-LC 128k track; muxer
    starts only after both tracks added (pendingSamples buffer); dims ×16;
    cacheDir temp → stream-copy to SAF uri.
  - Phase 9: audio — nullable AudioInfo on Project (schema still v1),
    AudioImporter (MediaExtractor+MediaCodec → audio/pcm.raw +
    waveform.bin, 50 peaks/s), PcmAudioPlayer (AudioTrack MODE_STREAM;
    feeder writes exactly one animation-length of PCM per loop, padded/
    truncated, so playbackHeadPosition is the master clock).
- **DEPLOYED 2026-07-07: repo github.com/DevMarvellous/animo, first CI build
  compiled GREEN with ZERO fix rounds, v0.1.0 released (Animo-v0.1.0.apk,
  1.26 MB).** Gotcha fixed: keystore-base64.txt had a trailing CRLF —
  secrets must be set byte-exact (strip CR/LF before gh secret set).
- **NEXT UP: on-phone testing on the TECNO Pop 8** — run the per-phase test
  checklists from the plan (inking latency at zoom, 24fps/20-frame playback,
  exports playable in gallery + WhatsApp, audio sync, force-kill autosave).
  Fix what the user reports; then v1.0 polish pass.
- Invariants: layers index 0 = bottom; celKey() in ProjectModels is the only
  place "layerId:frameId" is built; ABSENT cels-map key = transparent cel
  (nothing eagerly allocated any more); structural undo = "cel files ARE the
  disk snapshot — deletion deferred until the entry falls off its stack";
  orphan calc = before.cels.values − after.cels.values; never recycle()
  dropped layer bitmaps (DrawingView may still hold them); only the ACTIVE
  frame's slots live in RAM.
- kotlinc syntax-check: 5 residual "error:" lines are verified classpath
  artifacts (BigInteger noise from unresolved android.media types in
  AudioImporter/Mp4Exporter `flags and FLAG != 0` checks) — safe.
- **User decision: deployment DEFERRED to the end.** Commit locally per phase,
  syntax-check every file before commit. No push/CI/APK until user says deploy.
- Stroke data flow (Phase 3+): DrawingView builds smoothed Path and calls
  onStrokeFinished → EditorSession.commitStroke(path, brush) does undo
  snapshot + rasterize + markDirty. DrawingView holds NO authoritative state.
- Visual preview Artifact (update at each phase boundary so the user can SEE
  progress; redeploy the SAME url):
  https://claude.ai/code/artifact/45d51321-4a47-4169-98e9-e20ddc80afc4
- Known debt: nothing has compiled yet — expect type-error fixing rounds at
  first CI build. Keep code conservative (no experimental Compose APIs, text
  glyphs instead of icon artifacts, explicit lambda param types on callbacks
  whose types come from android.* classes).

## Deployment checklist (for when the user says "deploy")
- gh CLI is ALREADY authenticated as DevMarvellous (keyring, persists).
- Create public repo (user may prefer doing it himself on github.com):
  `gh repo create animo --public --source . --push` (run from project root)
- Set secrets from `C:\Users\1LUV\tools\animo-keys\`:
  `gh secret set KEYSTORE_B64 < keystore-base64.txt` and
  `gh secret set KEYSTORE_PASS` with contents of keystore-password.txt
- Push → `gh run watch --exit-status` → fix errors (cheap fast-fail compile
  step runs first) → when green, tag `v0.1.0` → Release APK appears →
  user downloads on phone from the repo's Releases page.
- First-build gate from the plan still applies: hello-world Phase 0 commit
  builds are long past; we'll debug the whole stack at once instead.

## The user
Non-technical (Expo background, no Kotlin). Claude writes ALL code; the user
only tests APKs on his phone and gives feedback. Explain things simply, no
jargon. Data cost matters to him — avoid large downloads.

## Hard rules
- **Primary target: TECNO Pop 8, Android 14 Go, 2 GB RAM.** Memory and input
  latency dominate every design decision. Performance verdicts only on
  release builds.
- **No local Gradle/Android SDK builds. Never install Android Studio/SDK.**
  All APKs are built by GitHub Actions; user downloads from GitHub Releases.
- Every compile error costs a ~5–10 min CI round trip. Before pushing, run
  the local syntax check (below). Small commits. Conservative Kotlin/Compose.
- **Never bump versions in `gradle/libs.versions.toml`** without a dedicated
  upgrade build. Pinned: Gradle 8.9, AGP 8.7.3, Kotlin 2.0.21, Compose BOM
  2024.12.01, JDK 17. No new dependencies without strong justification.
- This folder is a nested git repo; a stray repo exists at C:/Users/1LUV.
  Always verify `git rev-parse --show-toplevel` ends in `animation app`.
- Keystore + password live in `C:\Users\1LUV\tools\animo-keys\` (never commit;
  never print into CI logs — the repo is public). GitHub secrets:
  KEYSTORE_B64, KEYSTORE_PASS.

## Local tools (no PATH entries — call by full path)
- JRE/keytool: `C:\Users\1LUV\tools\jre17\jdk-17.0.19+10-jre\bin\`
- kotlinc: `C:\Users\1LUV\tools\kotlinc\bin\kotlinc.bat` (set JAVA_HOME to JRE first)
- gh CLI: `C:\Users\1LUV\tools\gh\bin\gh.exe`

## Syntax check before every COMMIT (not just push)
```powershell
$env:JAVA_HOME = "C:\Users\1LUV\tools\jre17\jdk-17.0.19+10-jre"
$files = (Get-ChildItem "app\src\main\java" -Recurse -Filter *.kt | % { '"'+$_.FullName+'"' }) -join ' '
cmd /c "`"C:\Users\1LUV\tools\kotlinc\bin\kotlinc.bat`" -nowarn $files -d `"$env:TEMP\animo-classes`" > out.txt 2>&1"
```
Then filter "error:" lines, IGNORING classpath artifacts matching:
"unresolved reference / overrides nothing / cannot access / does not override /
type mismatch / cannot infer / argument / none of the following / not
applicable / annotation ... is missing / delegate / suspension functions /
suspend function / illegal annotation / overload resolution". Anything else
("expecting", "unexpected token", "'val' cannot be reassigned", "explicit type
required") is likely REAL — fix it. Beware: inside `.apply {}` on an
unresolved-type receiver, assignments can falsely resolve to outer `val`s —
prefer explicit receivers (`p.color = …`) in paint/config builders.

## CI loop
`git push` → `gh run watch --exit-status` → on failure `gh run view --log-failed`.
Tags `v*` publish a GitHub Release with the APK (the user's download path).
Fast-fail step `:app:compileReleaseKotlin` runs before full assemble.

## Architecture anchors
- Single `:app` module; packages: ui / canvas / engine / data / audio / export.
- Drawing: live stroke as hardware Path on a custom View, rasterize to layer
  Bitmap on finger-up. SurfaceView+lockHardwareCanvas is the documented escape
  hatch if inking lags on-device.
- Memory: ~128 MB bitmap budget; default canvas 720p; only active frame
  full-res in RAM; cels on disk as lossless WebP (PNG < API 30) via CelCodec.
- Persistence: app-private filesDir/projects/{id}/, atomic temp+rename writes,
  manifest project.json with schemaVersion. SAF only for export/backup.
- Undo (Phase 3+): bounded-region bitmap snapshots, ~16–24 MB budget, disk
  spill. Not stroke replay.
