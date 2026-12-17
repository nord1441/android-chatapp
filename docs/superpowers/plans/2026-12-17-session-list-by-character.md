# 会話履歴のキャラクター別表示 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 履歴画面を「キャラクター一覧 → そのキャラの会話一覧」の2段階にする。

**Architecture:** `Screen.Sessions` は変えず、`SessionListViewModel` が選択中グループ（`GroupKey`）を持つ。表示用の `groups` と、選択中グループに絞った `items` を state に出す。DBは変更しない。

**Tech Stack:** Kotlin, Jetpack Compose (Material3), JUnit4 + kotlinx-coroutines-test, Compose UI test。

**Spec:** `docs/superpowers/specs/2026-12-17-session-list-by-character-design.md`

## Global Constraints
- DBスキーマ・`Entities.kt`・`Daos.kt` は変更しない。
- 既存の再開 / 削除 / 分岐表示 / Notion記録表示の挙動を変えない。
- 文言は `app/src/main/res/values/strings.xml` に追加する（日本語）。
- 削除済みキャラのグループ名は既存の `sessions_character_deleted`（「（削除されたキャラクター）」）を使う。
- 会話0件のキャラはグループに出さない。グループは最終会話が新しい順。

## Review Focus
- 選択中グループの会話をすべて削除 → グループ一覧へ自動で戻る。
- 選択中に別端末からの取り込み等で `sessions` が更新されても、選択は維持される（グループがまだ存在する限り）。
- 削除済みキャラのグループを選択 → 会話は表示され、再開不可表示が残り、「新しい会話」は従来動作（キャラ指定なし）。
- 画面を出入りした（`onScreenEntered`）ときは、常にグループ一覧から始まる。
- 現在のチャットのキャラと同じキャラで「新しい会話」→ `switchCharacter` の早期 return で何も起きない不具合を避ける。

---

### Task 1: ViewModel のグルーピングと選択

**Files:**
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/ui/sessions/SessionListViewModel.kt`
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/ui/sessions/SessionListViewModelTest.kt`

**Interfaces:**
- Produces（Task 2・3 が使う）:
  - `data class GroupKey(val characterId: Long?)`（null = 削除済みキャラのグループ）
  - `data class CharacterGroup(val key: GroupKey, val name: String?, val count: Int, val lastActivityText: String)`（`name` null = 削除済み）
  - `SessionListState` に追加: `groups: List<CharacterGroup> = emptyList()`, `selected: GroupKey? = null`。既存の `items` は「選択中なら選択グループの会話だけ、未選択なら空」にする。
  - `SessionListViewModel.selectGroup(key: GroupKey)`, `SessionListViewModel.back(): Boolean`（選択中ならグループ一覧に戻して true、未選択なら false）。
  - `SessionListViewModel.newConversation()` は選択中グループの `characterId`（削除済みグループ・未選択は null）を `port.newConversation(characterId)` に渡す。

- [ ] **Step 1: 失敗するテストを書く**（`FakeSessionPort.newConversation` を `(characterId: Long?)` に変え、`calls += "new:$characterId"` とする。既存テスト `newConversationCallsThePortAndOpensChat` などの期待値も `"new:null"` に更新）。setUp のデータは Miku=1 / Rin=2 / 削除済み=99。追加テスト:
  - `groupsAreSortedByLatestActivityAndCounted`: `vm.state.value.groups` が Rin(count 1) → Miku → 削除済み(name null) の順。
  - `charactersWithoutSessionsAreHidden`: 会話のないキャラ（id 3）が `groups` に出ない。
  - `itemsAreEmptyUntilAGroupIsSelected` / `selectGroupShowsOnlyThatCharactersSessions`: `selectGroup(GroupKey(2))` で `items` が id 10 だけ。
  - `deletedCharacterGroupShowsItsSessionsAsNotResumable`: `selectGroup(GroupKey(null))` で `items` が id 12、`canResume == false`。
  - `backReturnsToGroupsThenReportsFalse`: 選択後 `back()` が true で `selected == null`、もう一度 `back()` は false。
  - `deletingTheLastSessionOfTheSelectedGroupReturnsToGroups`: Rin を選択 → `confirmDelete` で id 10 を削除 → `selected == null`。
  - `selectionSurvivesListUpdates`: Miku を選択後、`port.rows` に別キャラの行を追加しても `selected` は Miku のまま。
  - `onScreenEnteredClearsSelection`: 選択後 `onScreenEntered()` で `selected == null`。
  - `newConversationPassesSelectedCharacterId`: Rin を選択して `newConversation()` → `calls` に `"new:2"`。未選択では `"new:null"`、削除済みグループ選択でも `"new:null"`。

- [ ] **Step 2: テストが落ちることを確認**
  Run: `./gradlew :app:testDebugUnitTest --tests '*SessionListViewModelTest'`
  Expected: コンパイルエラーまたは FAIL。

- [ ] **Step 3: 実装**。`combine` の結果を「全行（`SessionItem` に `characterId: Long?` を追加して保持）」とし、`groups` はそこから `characterId` ごとに集計する（`names` に無い id は `GroupKey(null)` に集約。`lastActivityText` は `SessionDateFormat`）。`selected` は別の `MutableStateFlow<GroupKey?>` ではなく `_state` に持ち、`combine` 側で現在の `selected` を読んで `items` を絞る。更新時に `selected` のグループが `groups` から消えていたら `selected = null` にする。`onScreenEntered` で `selected = null`。
  `SessionListPort.newConversation(characterId: Long?)` に変更（KDoc: null は現在のキャラのまま）。

- [ ] **Step 4: テストが通ることを確認**
  Run: `./gradlew :app:testDebugUnitTest --tests '*SessionListViewModelTest'`
  Expected: PASS。

- [ ] **Step 5: Commit**
  `git add app/src && git commit -m "feat: group session list by character in the view model"`

---

### Task 2: AppRoot の Port 実装と `switchCharacter` の同キャラ対応

**Files:**
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/ui/AppRoot.kt:120-127`
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/ui/ChatViewModel.kt`（`newConversation` 付近、811行目）
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/ui/ChatViewModelTest.kt`

**Interfaces:**
- Consumes: Task 1 の `SessionListPort.newConversation(characterId: Long?)`。
- Produces: `ChatViewModel.startConversationWith(characterId: Long?)`。null なら `newConversation()`。現在のキャラと同じ id なら `newConversation()`。違えば `switchCharacter(id)`。

- [ ] **Step 1: 失敗するテストを書く**（`ChatViewModelTest` の既存の `newConversationStartsNewSession` と同じ組み立てで）:
  - `startConversationWithSameCharacterStartsNewSession`: 現在のキャラの id を渡すと新しいセッションになり、キャラは変わらない。
  - `startConversationWithOtherCharacterSwitchesAndStartsNewSession`: 別キャラの id でそのキャラになり、新しいセッションになる。
  - `startConversationWithNullKeepsCharacter`: null で `newConversation()` と同じ結果。
- [ ] **Step 2: 落ちることを確認**
  Run: `./gradlew :app:testDebugUnitTest --tests '*ChatViewModelTest'`
  Expected: コンパイルエラー。
- [ ] **Step 3: 実装**。`ChatViewModel.startConversationWith` を上記のとおり実装し、`AppRoot` の `sessionListPort` の `newConversation(characterId)` から呼ぶ。
- [ ] **Step 4: 通ることを確認**
  Run: `./gradlew :app:testDebugUnitTest --tests '*ChatViewModelTest' --tests '*SessionListViewModelTest'`
  Expected: PASS。
- [ ] **Step 5: Commit**
  `git commit -am "feat: start a new conversation with the selected character"`

---

### Task 3: UI（グループ一覧・戻る処理・文言）

**Files:**
- Modify: `ui/sessions/SessionListContent.kt`, `ui/sessions/SessionListScreen.kt`（いずれも `app/src/main/kotlin/uk/nordtek/characterchat/` 配下）
- Modify: `app/src/main/res/values/strings.xml`（`sessions_*` の並びに追加）
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/ui/sessions/SessionListContentTest.kt`

**Interfaces:**
- Consumes: Task 1 の `SessionListState.groups/selected/items`, `selectGroup`, `back`。
- Produces: `SessionListCallbacks` に `onSelectGroup: (GroupKey) -> Unit = {}` を追加。

- [ ] **Step 1: 失敗するテストを書く**（既存の Compose テストの流儀で）:
  - `showsGroupRowsWithNameAndCountWhenNothingSelected`: キャラ名と「N件」が表示され、会話行は出ない。
  - `clickingAGroupCallsOnSelectGroup`。
  - `showsOnlySelectedSessionsAndCharacterNameInTitle`: 選択中は上部バーのタイトルがキャラ名（削除済みは「（削除されたキャラクター）」）になる。
  - `emptyStateShownWhenNoGroups`: `sessions_empty` が出る。
  - `backArrowCallsOnBackInBothModes`: ← は常に `cb.onBack` を呼ぶ（振り分けは Screen 側）。
- [ ] **Step 2: 落ちることを確認**
  Run: `./gradlew :app:testDebugUnitTest --tests '*SessionListContentTest'`
  Expected: FAIL。
- [ ] **Step 3: 実装**。`SessionListContent`: `selected == null` ならグループ行の `LazyColumn`（`key = { it.key.characterId }`、行は名前・件数・最終会話日時、`Role.Button`、最小高さ72dp）。選択中なら既存の `SessionRow` 一覧。タイトルは選択中のみキャラ名。`strings.xml` に `sessions_group_count`（`%1$d件`）と `sessions_group_last`（`最終 %1$s`）を追加。
  `SessionListScreen`: `SessionListCallbacks.onBack = { if (!vm.back()) onBack() }`、`onSelectGroup = vm::selectGroup`。さらに `BackHandler(enabled = state.selected != null) { vm.back() }` を追加し、`AppRoot` の BackHandler（チャットへ戻す）より内側で先に処理されるようにする。
- [ ] **Step 4: 全体テストとビルド**
  Run: `./gradlew :app:testDebugUnitTest :app:assembleDebug`
  Expected: PASS / BUILD SUCCESSFUL。
- [ ] **Step 5: Commit**
  `git commit -am "feat: character picker in the session list screen"`

- [ ] **Step 6: 実機確認項目を `docs/superpowers/manual-checks.md` に追記**: システムの戻るジェスチャーで「会話一覧 → キャラ一覧 → チャット」の順に戻ること、キャラ選択中の「新しい会話」でそのキャラのチャットが開くこと。
  `git commit -am "docs: add manual checks for the character session list"`
