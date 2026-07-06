# Animo — project instructions for Claude

Android 2D frame-by-frame animation app (RoughAnimator-style), native Kotlin +
Jetpack Compose chrome + custom DrawingView. Full plan (11 phases):
`C:\Users\1LUV\.claude\plans\okay-lets-plan-eventual-scone.md`

## STATUS (updated 2026-07-06 — keep this section current!)
- **Done (committed locally, NEVER compiled yet — zero builds have run):**
  - Phase 0: Gradle skeleton, pinned catalog, CI workflow, hello-world
  - Phase 1: project browser (create/open/rename/delete, atomic ProjectStore)
  - Phase 2: drawing canvas (DrawingView, pencil, pan/zoom/rotate, autosave)
- **User decision: deployment is DEFERRED to the end.** Build features first
  (Phase 3 → 4 → 5 → …), commit locally per phase, syntax-check every file.
  No pushing, no CI, no APK until the user says "let's deploy".
- **Next up: Phase 3** — brushes (pencil/pen/marker + eraser), size/opacity
  sliders, HSV color wheel + swatches/recents, undo/redo (region snapshots).
  Then Phase 4 (layers), Phase 5 (timeline), etc. per the plan file.
- Known debt: since nothing has compiled, expect a batch of type errors at
  first CI build. Mitigate by keeping code conservative and syntax-checked.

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

## Syntax check before every push
Run kotlinc over `app/src/main/java` with no classpath; ignore errors matching
"unresolved reference / overrides nothing / type mismatch / cannot infer /
suspension functions / illegal annotation class / overload resolution
ambiguity" (classpath artifacts — Android SDK absent locally). Anything else
(e.g. "expecting", "unexpected token") is a real syntax error: fix before push.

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
