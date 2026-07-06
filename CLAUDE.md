# Animo — project instructions for Claude

Android 2D frame-by-frame animation app (RoughAnimator-style), native Kotlin +
Jetpack Compose chrome + custom DrawingView. Full plan (11 phases):
`C:\Users\1LUV\.claude\plans\okay-lets-plan-eventual-scone.md`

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
