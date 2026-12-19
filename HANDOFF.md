# Builder Session Handoff

- **Last Completed:** Wave 0 spec freeze (`docs/native-port/{WAVE0-REPORT,PORT_PLAN,INVARIANTS}.md`) + OpenCode autonomous CI setup (`opencode.jsonc`, `.github/workflows/opencode-builder.yml`, `.github/workflows/android-kotlin.yml`, `.github/prompts/wave_builder.md`).
- **Build / Test Status:** `native/` Gradle project not yet scaffolded (Wave 1 pending).
- **Open Blockers:** None. Note: Wave 1's first Gradle build must verify KSP 2.3.16 ↔ Kotlin 2.5.0 compatibility (fallback rule documented in `docs/native-port/WAVE0-REPORT.md` §8).
- **Exact Next Task:** Execute **Wave 1** inside `native/`:
  1. Generate Gradle 9.9.4 wrapper (`native/gradlew`), `native/settings.gradle.kts`, `native/build.gradle.kts`, `native/gradle/libs.versions.toml` using the verified pins in `docs/native-port/WAVE0-REPORT.md` §3.
  2. Create `:app` shell (`MainActivity` + PULSE theme + nav skeleton), `:core:model` (domain types, `ReasonCode` 9 values, `BoundedLruMap`, `SafetyFilter`), `:core:designsystem` (exact `theme.ts` tokens, Archivo/ArchivoBlack/SpaceMono fonts copied from `assets/`, hard-shadow modifiers, `Windowing.kt`), and `:core:testing` (shared lock-test harness).
  3. Port Wave 1 lock tests (windowing literals, PULSE token table, `BoundedLruMap`, `SafetyFilter` regexes) and verify `./gradlew testDebugUnitTest assembleDebug` passes cleanly inside `native/`.
  4. Update `WHATS_NOT_BUILT.md` and `HANDOFF.md` with exact passing test counts and next Wave 2 entry point.
- **Last Updated (UTC):** 2026-12-19T15:25:00Z
