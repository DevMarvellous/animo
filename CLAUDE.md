# Animo — project instructions for Claude

Android 2D frame-by-frame animation app (RoughAnimator-style), native Kotlin +
Jetpack Compose chrome + custom DrawingView. Full plan (11 phases):
`C:\Users\1LUV\.claude\plans\okay-lets-plan-eventual-scone.md`

## STATUS (updated 2026-07-06 — UPDATE THIS SECTION AT EVERY PHASE BOUNDARY)
- **Done (committed locally, NEVER compiled yet — zero builds have run):**
  - Phase 0: Gradle skeleton, pinned catalog, CI workflow, hello-world
  - Phase 1: project browser (create/open/rename/delete, atomic ProjectStore)
  - Phase 2: drawing canvas (DrawingView, pan/zoom/rotate, debounced autosave)
  - Phase 3: brushes (pencil/pen/marker/eraser via BrushSettings), HSV color
    picker + swatches/recents, UndoManager (region snapshots, 24MB/40 steps,
    SRC-mode restore), editor tool rail + size/opacity sliders
  - Phase 4: layers — LayerPanel (add/delete/long-press-drag-reorder/rename/
    opacity/visibility/merge-down), FrameCompositor, MemoryBudget soft cap
    clamp(64MB/layerBytes, 3, 12), structural undo = Project snapshots with
    deferred cel-file deletion (UndoManager sealed entries), EditorSession
    per-layer slots + mutex-serialized ops, DrawingView blits the layer
    stack with the live stroke at the active layer's Z, orphan-cel GC
- **NEXT UP: Phase 5 — timeline** (largest UI phase; may split 5a/5b): frame
  strip (LazyRow thumbnails), add/dup/delete/reorder frames, exposure drag,
  multi-select, onion skin, loop playback (Choreographer + precomposited
  cache), thumbnails. Then 6 (reliability), 7-8 (exports), 9-10 (audio).
- Phase 4 invariants for later phases: layers index 0 = bottom; celKey() in
  ProjectModels is the only place the "layerId:frameId" key is built;
  merge-down bakes opacity into a copy-on-write NEW celId; structural undo
  = "cel files ARE the disk snapshot — deletion deferred until the entry
  falls off its stack"; never recycle() dropped layer bitmaps (DrawingView
  may still hold them).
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
