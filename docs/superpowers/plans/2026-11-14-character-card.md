# Character Card Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Export one character (settings + PMX model + motions) as a single PNG "card" and import such a card as a new character.

**Architecture:** A pure-JVM `card` package reads and writes the file (PNG + ZIP payload + 16-byte footer) and is tested without Android. A thin glue layer maps a `Character` to/from the card using the app's existing asset folders (`models/`, `motions/`). The card's picture is rendered offscreen (EGL pbuffer, existing native renderer, transparent backdrop), so the editor screen needs no on-screen preview. The editor gets an export button, the character list gets an import button.

**Tech Stack:** Kotlin, kotlinx-serialization-json 1.7.3 (already a dependency), `java.util.zip`, Android EGL14 + the existing JNI renderer (`libmmdchat`), Jetpack Compose, Robolectric/JUnit for tests.

**Spec:** `docs/superpowers/specs/2026-11-14-character-card-design.md`

## Before starting

The working tree holds uncommitted work from earlier changes (delayed replies, layout, transparency setting). Ask the user whether to commit it first, and work on a branch off that state, so card commits stay separate. Commit steps below apply **only if the user has asked for commits**; otherwise skip them. Run all Gradle commands from the project root with `JAVA_HOME=/var/home/nord14541/.jdks/jbr-21.0.11 ./gradlew --offline ...`.

## Global Constraints

- Card = PNG bytes, then ZIP payload, then a **16-byte footer**: payload length (8 bytes, little endian) + magic `CCCARD01` (8 bytes ASCII). The reader finds the payload from the last 16 bytes only.
- ZIP layout: `card.json` first, then `files/model/<path relative to the model folder>` and `files/motions/<name>.vmd`. `card.json` carries `version` (this plan: `1`) and uses only paths relative to `files/`, never absolute paths, tokens or ids.
- Never included: API keys, tokens, chat history, memory (Notion), background (image, video or setting), selected LLM, other characters.
- Picture: the character only, **no background** (transparent first; a plain single colour if transparent cannot be drawn). A configured background must never appear.
- Limits (same on export and import): model = at most 5,000 files and 1.5 GB total; each motion at most 64 MB; whole card at most 2 GB after expansion. Count bytes while expanding and stop when a limit is passed.
- Import is always a new character (never overwrites), the name is kept as is, and nothing is left behind on failure or cancel.
- Zip-slip: reject entry names with `..`, a leading `/`, `\`, an empty segment, or a duplicate name; extract only into a fresh token folder inside `filesDir/models/` or `filesDir/motions/`.
- Failure categories are fixed (`CardError`); UI shows fixed strings, never exception text.
- minSdk 29. Japanese UI strings. The app ships no MMD assets; the export notice reminds the user that asset terms are their responsibility.

## Review Focus

- Zip bomb / huge or many entries / a lying footer length → rejected with `TOO_LARGE` or `NOT_A_CARD`, and nothing stays on disk (Task 2).
- Entry names that escape the target folder (`../x`, `/abs`, `a\b`, duplicates) → `NOT_A_CARD`, no file written outside the new folder (Task 2).
- A PNG without footer, a truncated card, a card from a newer version (`version` 2) → `NOT_A_CARD` / `UNSUPPORTED_VERSION`, no crash (Task 1, Task 2).
- A character whose model or motion file is missing on disk, or has no model at all → export still works (missing parts dropped, references cleared; no model = settings-only card with a plain picture) (Task 3).
- A card with an empty/over-long name, control characters or a huge persona, out-of-range position values → import applies the editor's own rules (`CharacterInput`) so a card cannot create a character the editor would refuse (Task 2).

## File Structure

- Create `app/src/main/kotlin/uk/nordtek/characterchat/card/CardFormat.kt` — constants, `CardError`/`CardException`, `CardLimits`, footer read/write.
- Create `.../card/CardManifest.kt` — `@Serializable` `card.json` model and the `Character` ↔ manifest mapping.
- Create `.../card/CardWriter.kt` — writes picture + ZIP + footer to an `OutputStream`.
- Create `.../card/CardReader.kt` — `RandomAccessSource`, opens a card, reads the manifest, extracts entries with limits.
- Create `.../card/CardExporter.kt` — builds the file list of a `Character` (existing folders), checks limits, writes the card.
- Create `.../card/CardImporter.kt` — extracts into new folders, builds the `Character`, cleans up on failure.
- Create `.../avatar/AvatarSnapshot.kt` — offscreen EGL render to a `Bitmap`.
- Modify `app/src/main/cpp/MmdRenderer.{h,cpp}`, `NativeBridge.cpp`, `avatar/NativeRenderer.kt` — transparent/solid backdrop switch.
- Modify `ui/settings/CharacterPorts.kt`, `AppContainer.kt` — ports gain `exportCard` / `importCard`.
- Modify `ui/settings/CharacterEditorViewModel.kt`, `CharacterEditorContent.kt`, `CharacterSettingsScreen.kt` — export button, dialog, launcher.
- Modify `ui/settings/CharacterListViewModel.kt`, `CharacterListContent.kt` — import button.
- Modify `app/src/main/res/values/strings.xml`, `README.md`.
- Tests under `app/src/test/kotlin/uk/nordtek/characterchat/card/` and the existing `ui/settings/` tests.

---

### Task 1: Card file format (writer, reader, footer, manifest)

**Files:**
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/card/CardFormat.kt`, `CardManifest.kt`, `CardWriter.kt`, `CardReader.kt`
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/card/CardFormatTest.kt`

**Interfaces:**
- Produces:
  - `enum class CardError { NOT_A_CARD, UNSUPPORTED_VERSION, TOO_LARGE, NO_SPACE, IO, SNAPSHOT_FAILED }`; `class CardException(val error: CardError, cause: Throwable? = null) : Exception(error.name, cause)`.
  - `object CardLimits { const val MODEL_MAX_FILES = 5_000; const val MODEL_MAX_BYTES = 1_500L * 1024 * 1024; const val MOTION_MAX_BYTES = 64L * 1024 * 1024; const val CARD_MAX_BYTES = 2L * 1024 * 1024 * 1024 }`.
  - `object CardFormat { const val VERSION = 1; const val FOOTER_SIZE = 16; val MAGIC: ByteArray /* "CCCARD01" */; const val MANIFEST = "card.json"; const val MODEL_DIR = "files/model/"; const val MOTION_DIR = "files/motions/"; fun footer(payloadLength: Long): ByteArray; fun payloadLength(footer: ByteArray): Long? /* null = bad magic */ }`.
  - `@Serializable data class CardManifest(val version: Int, val name: String, val persona: String, val x: Float, val y: Float, val scale: Float, val rotYDeg: Float, val modelPmx: String?, val idleVmds: List<String>, val emotions: Map<String, CardEmotion>)` and `@Serializable data class CardEmotion(val morphs: List<MorphSpec>, val actionVmd: String?)` (emotion keys = `Emotion.tag`; paths are `files/…`-relative, e.g. `model/a.pmx`, `motions/0-idle.vmd`). `fun CardManifest.encode(): ByteArray` and `CardManifest.decode(bytes: ByteArray): CardManifest` (throws `CardException(NOT_A_CARD)` on bad JSON, `UNSUPPORTED_VERSION` when `version > CardFormat.VERSION`; unknown JSON keys ignored).
  - `class CardEntry(val path: String /* e.g. "files/motions/0-idle.vmd" */, val open: () -> InputStream)`.
  - `object CardWriter { fun write(png: ByteArray, manifest: CardManifest, entries: List<CardEntry>, out: OutputStream) }` — writes `png`, then a ZIP (STORED, `card.json` first, then entries in order), then the footer.
  - `interface RandomAccessSource : Closeable { val size: Long; fun openAt(offset: Long): InputStream }`; `class FileSource(file: File) : RandomAccessSource`.
  - `class CardReader private constructor(...)` with `companion fun open(source: RandomAccessSource): CardReader` (throws `CardException(NOT_A_CARD)` when size < 16, the magic is wrong, or the payload length is `<= 0` or `> size - 16`), `val manifest: CardManifest`, `fun forEachEntry(action: (path: String, data: InputStream) -> Unit)` (sequential, skips `card.json`).

- [ ] **Step 1: Write the failing tests** in `CardFormatTest` (plain JUnit, temp files):
  - `roundTripKeepsManifestAndEntries`: write a small fake PNG (`byteArrayOf(0x89, 'P'.code.toByte(), …)` plus 10 arbitrary bytes), a manifest, two entries; read back through `FileSource` → `manifest == original`, `forEachEntry` yields both paths with identical bytes, in order.
  - `cardStartsWithTheOriginalPngBytes`: the first `png.size` bytes of the written file equal `png`.
  - `footerIsSixteenBytesAndRoundTrips`: `CardFormat.footer(123456789012L).size == 16`, `payloadLength(...) == 123456789012L`, and a footer with one magic byte changed returns `null`.
  - `fileWithoutFooterIsNotACard`: a plain PNG-like byte array → `CardReader.open` throws `CardException` with `NOT_A_CARD`; likewise a file shorter than 16 bytes and a footer whose length exceeds the file.
  - `newerVersionIsUnsupported`: a manifest with `version = 2` → `open(...).manifest` throws `UNSUPPORTED_VERSION`; `version = 1` with an unknown extra JSON key decodes fine.
  - `brokenManifestJsonIsNotACard`: payload whose `card.json` is `"{"` → `NOT_A_CARD`.
- [ ] **Step 2: Run** `./gradlew --offline :app:testDebugUnitTest --tests '*CardFormatTest'` — expected: compile error / FAIL (types not defined).
- [ ] **Step 3: Implement** the four files with the signatures above. Use `java.util.zip.ZipOutputStream` with `setMethod(STORED)` is awkward (needs sizes/CRC): write entries DEFLATED with `setLevel(0)` instead — same effect, streaming-friendly. Read with `ZipInputStream` over `source.openAt(size - 16 - payloadLength)` limited to `payloadLength` bytes (a small `LimitedInputStream`); read `card.json` as the first entry (fail `NOT_A_CARD` if the first entry is something else). Footer integers little-endian via `ByteBuffer`.
- [ ] **Step 4: Run** the same command — expected: PASS (all tests above).
- [ ] **Step 5: Commit** (only if asked): `git add app/src/main/kotlin/uk/nordtek/characterchat/card app/src/test/kotlin/uk/nordtek/characterchat/card && git commit -m "feat(card): card file format (png + zip + footer)"`

---

### Task 2: Import (extract safely, build the character)

**Files:**
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/card/CardImporter.kt`
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/card/CardReader.kt` (only if a hook for byte counting is needed)
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/card/CardImporterTest.kt`

**Interfaces:**
- Consumes: Task 1 (`CardReader`, `CardManifest`, `CardLimits`, `CardException`, `FileSource`, `CardWriter`).
- Produces: `class CardImporter(private val filesDir: File, private val newToken: () -> String = { UUID.randomUUID().toString().replace("-", "").take(16) })` with `fun import(source: RandomAccessSource, checkpoint: () -> Unit = {}): Character` — returns an **unsaved** `Character(id = 0, …)` whose paths are absolute (`filesDir/models/m<token>/<rel>`, `filesDir/motions/<token>-<name>.vmd`). Throws only `CardException`. On any exception (including cancellation via `checkpoint` throwing) every file and folder it created is deleted before rethrowing. `ENOSPC`-style `IOException` (message contains `ENOSPC` or "No space left") maps to `NO_SPACE`, other `IOException` to `IO`.
- Import-side rules: name = `CharacterInput.sanitizeLine(name, NAME_MAX).trim()`, if blank → `"キャラクター"`; persona = `CharacterInput.sanitizePersona`; x/y/scale/rotY clamped with `CharacterInput` ranges (NaN → default `0/0/1/0`); morph names `sanitizeLine(.., MORPH_NAME_MAX)`, weights `clampWeight`, at most `MAX_MORPH_ROWS` per emotion; at most `MAX_IDLE_MOTIONS` idle motions; unknown emotion tags dropped (`Emotion.fromTag`); a manifest path that is not among the card's entries is dropped (idle) or cleared (model/action).

- [ ] **Step 1: Write the failing tests** in `CardImporterTest` (temp `filesDir`, build cards with `CardWriter`):
  - `importsModelMotionsAndSettingsAsNewCharacter`: card with `files/model/a.pmx`, `files/model/tex/t.png`, `files/motions/0-idle.vmd`, an emotion with a morph and `actionVmd`; result has `id == 0L`, `modelPmx` under `filesDir/models/m<token>/a.pmx` and the file's bytes match, `tex/t.png` exists beside it, `idleVmds` and the action point to existing files under `filesDir/motions/`.
  - `twoImportsOfTheSameCardAreIndependent`: import twice (different tokens) → different folders; deleting the first folder leaves the second intact.
  - `zipSlipEntriesAreRejectedAndNothingIsWritten` (parameterised over `../evil.txt`, `/abs.txt`, `a\\b.txt`, `files/model/../../x`, `files/model//x`): `NOT_A_CARD`; `filesDir` contains no new file or directory anywhere (walk it) and nothing was written outside it.
  - `duplicateEntryNamesAreRejected`: two entries with the same path → `NOT_A_CARD`, nothing left.
  - `modelOverFileCountLimitIsTooLarge`: use a reader limit override — give `CardImporter` an optional constructor parameter `limits: Limits = Limits()` where `data class Limits(val modelFiles: Int = CardLimits.MODEL_MAX_FILES, val modelBytes: Long = CardLimits.MODEL_MAX_BYTES, val motionBytes: Long = CardLimits.MOTION_MAX_BYTES, val cardBytes: Long = CardLimits.CARD_MAX_BYTES)`; with `modelFiles = 2` and 3 model entries → `TOO_LARGE`, nothing left. Same for `motionBytes`, `modelBytes`, `cardBytes` (a stream that declares small sizes but expands past the limit still stops: write the entry data larger than the limit).
  - `cancellationCleansUp`: `checkpoint` throws `CancellationException` on the 2nd call → exception propagates, nothing left.
  - `manifestFieldsAreSanitizedLikeTheEditor`: name `"  "` → `"キャラクター"`; 80-char name → 40 chars; persona with a control char → cleaned; `x = 9f` → `1f`, `scale = Float.NaN` → `1f`; 12 morph rows → 8; 30 idle motions → 20; weight `5f` → `1f`; unknown emotion tag dropped.
  - `missingReferencedFilesAreDropped`: manifest names `model/none.pmx` that is not an entry → `modelPmx == null`; idle path missing → removed from `idleVmds`.
  - `ioErrorMapsToCategory`: a source whose stream throws `IOException("No space left on device")` → `NO_SPACE`; another `IOException` → `IO`.
- [ ] **Step 2: Run** `./gradlew --offline :app:testDebugUnitTest --tests '*CardImporterTest'` — expected: FAIL (not defined).
- [ ] **Step 3: Implement `CardImporter.import(source, checkpoint): Character`.** Approach: open `CardReader`; pre-check the manifest; validate each entry path with one `validEntryPath(path: String): Boolean` helper (shared with the exporter's test) before any write; create `models/m<token>/` lazily; stream-copy with a counting loop that checks `checkpoint()` per chunk and the limits; keep a list of created targets and delete them in a `catch`/`finally` on failure. Build the `Character` after all files are on disk.
- [ ] **Step 4: Run** the same command — expected: PASS.
- [ ] **Step 5: Commit** (only if asked): `git commit -m "feat(card): safe card import"` with the files above.

---

### Task 3: Export (collect files, check limits, write the card)

**Files:**
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/card/CardExporter.kt`
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/card/CardExporterTest.kt`

**Interfaces:**
- Consumes: Task 1 (`CardWriter`, `CardManifest`, `CardEntry`, `CardLimits`, `CardException`), Task 2's `CardImporter` (round-trip test only).
- Produces: `class CardExporter(private val filesDir: File, private val limits: CardImporter.Limits = CardImporter.Limits())` with `fun export(character: Character, png: ByteArray, out: OutputStream)`; throws only `CardException` (`TOO_LARGE` when the model folder or a motion exceeds the limits, `IO`/`NO_SPACE` as in Task 2). It never touches the database.
- Rules: the model folder is the parent directory of `character.modelPmx`, and must lie inside `filesDir/models/` (otherwise treat the model as absent); all files under it (recursively) go to `files/model/<relative path>`; every motion (idle + emotion actions, distinct) must lie inside `filesDir/motions/` and exist, goes to `files/motions/<index>-<sanitized file name>.vmd`; a model or motion path that is missing on disk or outside those folders is dropped / cleared in the manifest (never fails the export); `modelPmx == null` → settings-only card.

- [ ] **Step 1: Write the failing tests** in `CardExporterTest` (temp `filesDir`):
  - `roundTripThroughImporterRestoresTheCharacter`: export a character with model folder (`a.pmx`, `tex/t.png`), 2 motions, emotion map, transform; import with `CardImporter` → name, persona, transform, emotion morphs equal; model/motion bytes equal; paths differ (new token).
  - `cardOpensStartsWithPngBytes`: the exported bytes start with the given `png` bytes.
  - `settingsOnlyCardWhenNoModel`: `modelPmx = null`, no motions → card with only `card.json`; import returns `modelPmx == null`.
  - `missingFilesAreDroppedNotFatal`: model path points to a deleted file and one idle motion is deleted → export succeeds; imported character has `modelPmx == null` and only the surviving motion.
  - `pathsOutsideOurFoldersAreIgnored`: `modelPmx = "/etc/hosts"` → treated as absent; nothing from outside `filesDir` is included.
  - `oversizedModelOrMotionIsTooLarge`: with `Limits(modelFiles = 1)` and a 2-file model folder → `TOO_LARGE` and nothing was written to `out` (check `out.size() == 0`; compute sizes before writing); likewise `motionBytes`, and `cardBytes` for the total.
  - `exportedManifestHasNoAbsolutePathsOrIds`: decode `card.json` → every path starts without `/` and contains neither `filesDir` text nor the token folder name.
- [ ] **Step 2: Run** `./gradlew --offline :app:testDebugUnitTest --tests '*CardExporterTest'` — expected: FAIL.
- [ ] **Step 3: Implement `CardExporter.export`.** Approach: first pass computes the plan (list of `CardEntry` with sizes) and enforces limits **before writing a byte**; second pass calls `CardWriter.write` streaming each file from disk.
- [ ] **Step 4: Run** the same command and `*CardImporterTest` — expected: PASS.
- [ ] **Step 5: Commit** (only if asked): `git commit -m "feat(card): card export"`.

---

### Task 4: Render the character offscreen, no background

**Files:**
- Modify: `app/src/main/cpp/MmdRenderer.h`, `MmdRenderer.cpp`, `NativeBridge.cpp`
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/avatar/NativeRenderer.kt`
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/avatar/AvatarSnapshot.kt`
- Modify: `app/src/debug/kotlin/uk/nordtek/characterchat/debug/AvatarDebugActivity.kt` (a "Snapshot" button for the device check)
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/avatar/AvatarSnapshotTest.kt` (pure-JVM parts only)

**Interfaces:**
- Produces:
  - Native: `nativeSetBackdrop(handle: Long, enabled: Boolean, r: Float, g: Float, b: Float, a: Float)` in `NativeRenderer`. When `enabled`, `MmdRenderer::renderFrame` clears to `(r,g,b,a)` and does **not** call `m_background.draw()`; when disabled behaviour is unchanged (clear to opaque black, draw background).
  - `object SnapshotMath { fun flipRowsInPlace(rgba: ByteArray, width: Int, height: Int); fun backdrop(transparentSupported: Boolean): FloatArray /* [0,0,0,0] or the plain colour 0.17,0.18,0.19,1 */ }` — pure, unit-tested.
  - `class AvatarSnapshot(private val io: CoroutineDispatcher = Dispatchers.Default)` with `suspend fun capture(modelPmx: String?, idleVmds: List<String>, x: Float, y: Float, scale: Float, rotYDeg: Float, width: Int = 768, height: Int = 1024): Bitmap?` — returns `null` on any GL/native failure (never throws except cancellation). `modelPmx == null` → returns a `width × height` bitmap filled with the plain colour (no GL needed).
- How `capture` works (the signature and the device check decide the rest): a dedicated thread creates an EGL pbuffer surface (`eglCreatePbufferSurface`, RGBA8, same config search as `AvatarRenderThread.initEgl`), `nativeInit`, `nativeResize`, `nativeSetSphereEnabled(false)`, `nativeSetBackdrop(enabled = true, backdrop)`, loads model and idle motions, `nativeSetTransform(x, y, scale, rotYDeg, 0f, 0f)`, renders about 30 frames (elapsed 0.0 … ~1.0 s) so the idle pose settles, `glReadPixels` the last frame, flips rows, builds an `ARGB_8888` `Bitmap`, destroys everything in `finally`. If a pbuffer with alpha cannot be created or the native call is missing, retry once with the plain-colour backdrop.

- [ ] **Step 1: Write the failing test** `AvatarSnapshotTest`: `flipRowsInPlace` on a 2×3 RGBA array swaps the first and last rows and leaves the middle row; `backdrop(true)` is `[0,0,0,0]` and `backdrop(false)` has alpha `1`.
- [ ] **Step 2: Run** `./gradlew --offline :app:testDebugUnitTest --tests '*AvatarSnapshotTest'` — expected: FAIL.
- [ ] **Step 3: Implement** `SnapshotMath`, the native backdrop switch (C++ member `setBackdrop(bool, float, float, float, float)`; JNI function `Java_uk_nordtek_characterchat_avatar_NativeRenderer_nativeSetBackdrop`; Kotlin `external fun`), and `AvatarSnapshot`. Do not change `AvatarRenderThread` behaviour.
- [ ] **Step 4: Run** the unit test (expected PASS), then `./gradlew --offline :app:assembleDebug` (expected: native build succeeds).
- [ ] **Step 5: Device check** (cannot be unit-tested). Add a "Snapshot" button to `AvatarDebugActivity` that calls `AvatarSnapshot().capture(...)` with the model/motions already chosen there and writes `getExternalFilesDir(null)/snapshot.png`. Then: `./gradlew --offline :app:installDebug`; open the debug activity (`adb shell am start -n uk.nordtek.characterchat/.debug.AvatarDebugActivity`), pick a PMX folder, press Snapshot, `adb pull /sdcard/Android/data/uk.nordtek.characterchat/files/snapshot.png <scratchpad>` and view the PNG. Expected: the character on a transparent background (checkerboard in an image viewer), no background image/video, correct orientation (not upside down), not black. If the edges show dark fringes, un-premultiply or premultiply as needed so the PNG looks right on a light and a dark background.
- [ ] **Step 6: Commit** (only if asked): `git commit -m "feat(avatar): offscreen character snapshot without background"`.

---

### Task 5: Ports and app wiring

**Files:**
- Modify: `ui/settings/CharacterPorts.kt`, `app/src/main/kotlin/uk/nordtek/characterchat/AppContainer.kt`
- Modify (test fakes): `app/src/test/kotlin/uk/nordtek/characterchat/ui/settings/CharacterEditorViewModelTest.kt` (`FakeEditorPort`), `CharacterListViewModelTest.kt` (its fake port)
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/card/CardPortTest.kt`

**Interfaces:**
- Consumes: `CardExporter`, `CardImporter`, `AvatarSnapshot`, `CardException`, `CardError`.
- Produces:
  - `CharacterEditorPort.exportCard(character: Character, dest: Uri)` — snapshot (PNG-compress the bitmap), `CardExporter.export` into `contentResolver.openOutputStream(dest)`, throws `CardException`; on any failure deletes the partly written document (`DocumentsContract.deleteDocument`, ignore errors).
  - `CharacterListPort.importCard(source: Uri): Long` — opens the Uri through `contentResolver.openFileDescriptor(uri, "r")`, wraps it in a `RandomAccessSource` (`FdSource`, using `FileInputStream(fd).channel.position(offset)`), runs `CardImporter` on `dispatchers.io` holding the existing `characterAssets` sweep gate (`gate.awaitIdle()` first), saves with `characters.save(character)`, returns the new id; if the save fails, releases the imported assets (`characterAssets.releaseAssets(character.assetPaths())`) and rethrows as `CardException(IO)`.
  - `class FdSource(pfd: ParcelFileDescriptor) : RandomAccessSource`.
  - `fun interface CardPicture { suspend fun render(character: Character): ByteArray }` (PNG bytes of the card's picture; production implementation = `AvatarSnapshot` + `Bitmap.compress(PNG)`, tests pass a fake) and `class CardService(exporter: CardExporter, importer: CardImporter, picture: CardPicture, characters: CharacterRepository, assets: CharacterAssets, io: CoroutineDispatcher)` with `suspend fun exportTo(character: Character, out: OutputStream)` and `suspend fun importFrom(source: RandomAccessSource): Long` (new file `card/CardService.kt`). `CharacterAssets` gains `suspend fun awaitIdle() = gate.awaitIdle()` so `importFrom` waits for a running start-up sweep before it creates files.
- Both fakes get recording fields: `FakeEditorPort.exported = mutableListOf<Pair<Character, Uri>>()` + `exportError: CardException?`; the list fake gets `imported = mutableListOf<Uri>()`, `importResult: Long`, `importError: CardException?`.

- [ ] **Step 1: Write the failing test** `CardPortTest` (Robolectric, real temp `filesDir`, no GL): a fake `CardPicture` returning fixed PNG bytes (no GL): `exportThenImportThroughPortsKeepsTheCharacter` using small real files and the real `CharacterRepository` on an in-memory Room database; so the test drives `CardService` directly. Assertions: round trip equal; `importFrom` with a source that is not a card throws `NOT_A_CARD` and `characters` is unchanged; a save failure releases the imported files (folder gone).
- [ ] **Step 2: Run** `./gradlew --offline :app:testDebugUnitTest --tests '*CardPortTest'` — expected: FAIL.
- [ ] **Step 3: Implement** `CardService` (new file `card/CardService.kt`), `FdSource`, the two port methods (delegating to `CardService`) in `AppContainer`, and update both fakes so existing tests compile.
- [ ] **Step 4: Run** `./gradlew --offline :app:testDebugUnitTest` — expected: all PASS.
- [ ] **Step 5: Commit** (only if asked): `git commit -m "feat(card): ports and container wiring"`.

---

### Task 6: Editor export button and character-list import button

**Files:**
- Modify: `ui/settings/CharacterEditorViewModel.kt`, `CharacterEditorContent.kt`, `CharacterSettingsScreen.kt`, `CharacterListViewModel.kt`, `CharacterListContent.kt`
- Modify: `app/src/main/res/values/strings.xml`
- Test: extend `CharacterEditorViewModelTest.kt`, `CharacterEditorContentTest.kt`, `CharacterListViewModelTest.kt`, `CharacterListContentTest.kt`

**Interfaces:**
- Consumes: Task 5 ports and `CardException.error`.
- Produces:
  - `enum class CardProblem { NOT_A_CARD, UNSUPPORTED_VERSION, TOO_LARGE, NO_SPACE, IO, SNAPSHOT_FAILED }` (in `ui/settings`), mapping from `CardError` 1:1.
  - Editor state: `CharacterEditorState.exporting: Boolean`, `exportProblem: CardProblem?`, `confirmExport: Boolean`, `justExported: Boolean`. VM: `requestExport()` (sets `confirmExport` unless `busy != NONE`, `loading`, `loadFailed`), `dismissExport()`, `exportCard(dest: Uri)` (builds the `Character` from the **current draft** exactly like `save()` does — extract that construction into `private fun draftCharacter(s: CharacterEditorState): Character` and use it in both — calls `port.exportCard`, sets `exporting` while running, then `justExported = true` or `exportProblem`), `exportShown()`.
  - Editor callbacks: `onRequestExport`, `onConfirmExport` (launches the SAF `CreateDocument("image/png")`, default name `"<name>.png"` with `/\:*?"<>|` replaced by `_`), `onDismissExport`, `onExportShown`. A "カードを書き出す" button in the form (tag `EditorTags.EXPORT`), disabled while `busy != NONE || exporting`; a confirm dialog (title/body from strings) with the asset-terms reminder; a toast on success; the problem as a fixed string.
  - List state: `CharacterListState.importing: Boolean`, `importProblem: CardProblem?`. VM: `importCard(source: Uri)` calls `port.importCard(source)` while `importing` is true (a second call during that time is ignored); on success the list updates through the existing `characters` flow; on failure it sets `importProblem`; `importShown()` clears the problem. List callbacks: `onImportCard` (launches `OpenDocument` for `image/png`; tag `ListTags.IMPORT` or reuse a new `CharacterListTags` object next to the callbacks) and a secondary button next to the existing "新しいキャラクター" FAB.
  - Strings (exact Japanese): `editor_export_card` = `カードを書き出す`; `editor_export_confirm_title` = `カードを書き出しますか？`; `editor_export_confirm_body` = `モデルやモーションの利用規約を確認し、渡してよい素材だけを書き出してください。書き出したカードには、モデル・モーション・設定が入ります。APIキーや会話履歴は入りません。`; `editor_export_confirm_ok` = `書き出す`; `editor_export_done` = `カードを書き出しました`; `character_import_card` = `カードを取り込む`; `card_err_not_a_card` = `キャラクターカードではありません`; `card_err_unsupported` = `このカードは新しいバージョンのため取り込めません`; `card_err_too_large` = `サイズが大きすぎます`; `card_err_no_space` = `空き容量が足りません`; `card_err_io` = `読み書きに失敗しました`; `card_err_snapshot` = `キャラクターの画像を作れませんでした`.

- [ ] **Step 1: Write the failing tests:**
  - Editor VM: `exportUsesTheCurrentUnsavedDraft` (change the name after load, call `requestExport()` → `confirmExport == true`, `exportCard(uri)` → `port.exported.single().first.displayName` is the edited name and `port.saved` is empty); `exportIsBlockedWhileBusyOrLoading`; `exportFailureShowsAProblemAndKeepsTheForm` (`exportError = CardException(TOO_LARGE)` → `exportProblem == TOO_LARGE`, draft unchanged, `exporting == false`); `dismissExportClearsTheDialog`.
  - Editor content (Robolectric Compose): the export button is shown and has `EditorTags.EXPORT`; with `exporting = true` it is disabled; the confirm dialog shows the body text when `confirmExport = true`.
  - List VM: `importCardShowsNoProblemOnSuccess` (fake returns an id), `importFailureSetsProblem` (`importError = CardException(NOT_A_CARD)` → `importProblem == NOT_A_CARD`), `importShownClearsTheProblem`, importing twice quickly while `importing` is ignored.
  - List content: the import button is present (also in the empty state) and calls `onImportCard`; a problem text appears for `importProblem`.
- [ ] **Step 2: Run** `./gradlew --offline :app:testDebugUnitTest --tests '*CharacterEditor*' --tests '*CharacterList*'` — expected: FAIL.
- [ ] **Step 3: Implement** the state, ViewModel methods, callbacks, composables, the launchers in `CharacterSettingsScreen.kt` (`rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png"))` for export and `OpenDocument()` with `arrayOf("image/png", "*/*")` for import — some providers label the card `application/octet-stream`), and the strings above.
- [ ] **Step 4: Run** `./gradlew --offline :app:testDebugUnitTest` — expected: all PASS.
- [ ] **Step 5: Commit** (only if asked): `git commit -m "feat(card): export button in the editor, import in the character list"`.

---

### Task 7: End-to-end check on the device and docs

**Files:**
- Modify: `README.md` (one bullet under 主な機能; one line in 既知の制限: cards sent through apps that recompress images lose their data — send as a file)
- Modify: `docs/superpowers/manual-checks.md` (a short "キャラクターカード" checklist with the steps below)

- [ ] **Step 1: Full test run:** `./gradlew --offline :app:testDebugUnitTest` — expected: all PASS, 0 failures.
- [ ] **Step 2: Install:** `./gradlew --offline :app:installDebug` — expected: `Installed on 1 device.`
- [ ] **Step 3: Export check on the device:** open the editor of an existing character with a model, press 「カードを書き出す」, confirm, save as `card.png`. `adb pull` the file and view it: a normal PNG of the character with a transparent background, no background image. Check `adb shell ls -l` size is about model size + picture.
- [ ] **Step 4: Import check:** in the character list press 「カードを取り込む」, pick `card.png`. Expected: a new character with the same name (a second entry, the original untouched), selectable, shows the model and plays the idle motion; its emotion mapping matches.
- [ ] **Step 5: Bad-input checks:** import a plain screenshot PNG → 「キャラクターカードではありません」; import a card cut in half (`head -c` half) → the same message; neither leaves a new character or new folders (`adb shell run-as uk.nordtek.characterchat ls files/models` shows no extra folder).
- [ ] **Step 6: Background privacy check:** set a distinctive background in 設定 → 背景, export again → the picture shows no trace of it.
- [ ] **Step 7: Update the docs, then commit** (only if asked): `git commit -m "docs: character card"`.
