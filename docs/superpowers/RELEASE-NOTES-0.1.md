# Release notes — CharacterChat 0.1 (release candidate)

`versionName "0.1"`, `versionCode 1` (kept at 0.1: no device verification has happened yet, so it is not called 1.0).

## What is in the build

- Android app (minSdk 29, targetSdk 34, arm64-v8a only) with a native MMD renderer (`libmmdchat.so`: Saba, Bullet3, glm, spdlog, stb_image).
- Characters imported by the user (PMX/VMD), chat with streaming replies and emotion-driven morphs/actions, image/video/default background.
- LLM providers: OpenAI-compatible, Anthropic, Gemini, Sakana (BYOK; keys encrypted with an Android Keystore key).
- MCP servers (Bearer / OAuth) with per-tool switches; Notion memory (one dedicated database, policy-enforced scope, offline queue with retry).
- Release build: R8 minify + resource shrinking (`app/proguard-rules.pro`), unsigned unless `RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD` are supplied. No MMD models/motions or other third-party assets are bundled.
- Licenses: `THIRD_PARTY_LICENSES.md` and the bundled `THIRD_PARTY_LICENSES.txt` (shown in the app) cover native and Kotlin/Android libraries (inventory from `releaseRuntimeClasspath`).

## Hardening batch included (from earlier review notes)

- Keystore: the key (and with it every stored secret) is regenerated only on `KeyPermanentlyInvalidatedException` or a missing alias; `UnrecoverableKeyException` is treated as transient (entries kept).
- API keys are written durably; keys shorter than 12 characters are fully masked.
- Model names must match `[A-Za-z0-9._:/-]{1,128}` (inline Japanese error otherwise).
- MCP server URLs are stored trimmed; `default.png` is never deleted when switching backgrounds; MIME-less video files are detected by extension.
- Deleting a session runs in the application scope; the Notion settings screen re-reads the cached database status on entry/resume and keeps the last discovery failure (e.g. unreadable structure) visible.

## Verification

Automated (done): 1042 JVM/Robolectric unit tests pass; `assembleDebug`, `assembleRelease` succeed; `lintRelease` has 0 errors (16 dependency-update warnings and the intentional arm64-only ChromeOS ABI warning remain); the release dex keeps all 16 `NativeRenderer` native methods and `libmmdchat.so` exports 16 matching `Java_uk_nordtek_characterchat_avatar_NativeRenderer_*` symbols.

Deferred (NOT done, needs a device/accounts): everything in `docs/superpowers/manual-checks.md` under 「必須（出荷前）」 — Notion real response formats, Notion OAuth and token refresh, end-to-end memory write/readback, Sakana tools/streaming, Keystore behaviour, avatar rendering/lifecycle on the release build, and visual checks of every screen. Nothing in this build has been run on a device.

## Known limitations

- Sakana tool calling unverified (disabled); Notion `notion-fetch` / `create-pages` / `search` output formats unverified (parsers fail closed: memory may not work until checked).
- Plain Markdown links in LLM-written Notion text remain a possible data-exfiltration vector (auto-fetching constructs are rejected).
- `update_content` is disabled; only `update_properties` and `insert_content` are allowed.
- Not addressed: Gemini `thoughtSignature` round-trip, UNREADABLE as a BLOCKED state, the 6 h cached property deny-list (allow-list would be stricter), relation-column LLM writes beyond the type deny-list, `targetSdk` bump.
- arm64-v8a only.
