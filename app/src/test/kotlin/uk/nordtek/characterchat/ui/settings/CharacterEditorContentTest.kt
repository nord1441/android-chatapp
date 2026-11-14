package uk.nordtek.characterchat.ui.settings

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode
import uk.nordtek.characterchat.avatar.Emotion

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CharacterEditorContentTest {
    @get:Rule val rule = createComposeRule()
    private val calls = mutableListOf<String>()
    private val cb = CharacterEditorCallbacks(
        onBack = { calls += "back" },
        onName = { calls += "name:$it" },
        onPersona = { calls += "persona:$it" },
        onPickModel = { calls += "pickModel" },
        onClearModel = { calls += "clearModel" },
        onPickMotions = { calls += "pickMotions" },
        onRemoveIdle = { calls += "removeIdle:$it" },
        onAddMorph = { calls += "addMorph:${it.tag}" },
        onMorphName = { e, k, n -> calls += "morphName:${e.tag}:$k:$n" },
        onMorphWeight = { e, k, w -> calls += "morphWeight:${e.tag}:$k:$w" },
        onRemoveMorph = { e, k -> calls += "removeMorph:${e.tag}:$k" },
        onPickAction = { calls += "pickAction:${it.tag}" },
        onClearAction = { calls += "clearAction:${it.tag}" },
        onX = { calls += "x:$it" },
        onY = { calls += "y:$it" },
        onScale = { calls += "scale:$it" },
        onRotY = { calls += "rot:$it" },
        onResetTransform = { calls += "reset" },
        onSave = { calls += "save" },
        onConfirmDiscard = { calls += "discard" },
        onDismissDiscard = { calls += "keep" },
        onRequestExport = { calls += "requestExport" },
        onConfirmExport = { calls += "confirmExport" },
        onDismissExport = { calls += "dismissExport" },
        onExportShown = { calls += "exportShown" },
    )

    private fun ready(draft: CharacterDraft = CharacterDraft(), block: CharacterEditorState.() -> CharacterEditorState = { this }) =
        CharacterEditorState(loading = false, draft = draft).block()

    private fun show(state: CharacterEditorState) = rule.setContent { CharacterEditorContent(state, cb) }

    private fun SemanticsNodeInteraction.setProgress(v: Float) = performSemanticsAction(SemanticsActions.SetProgress) { it(v) }

    @Test fun showsAllSectionsAndTheHint() {
        show(ready())
        rule.onNodeWithText("キャラクターを作成").assertExists()
        rule.onNodeWithText("表示名").assertExists()
        rule.onNodeWithText("キャラクターの口調や性格を書いてください").assertExists()
        rule.onNodeWithText("0 / 2000").assertExists()
        rule.onNodeWithText("PMXフォルダを選ぶ").performScrollTo().assertExists()
        rule.onNodeWithText("モデル未設定").performScrollTo().assertExists()
        rule.onNodeWithText("待機モーション").performScrollTo().assertExists()
        rule.onNodeWithText("VMDを追加").performScrollTo().assertExists()
        rule.onNodeWithText("感情マッピング").performScrollTo().assertExists()
        rule.onNodeWithText("表示位置").performScrollTo().assertExists()
        rule.onNodeWithText("保存").performScrollTo().assertExists()
        Emotion.entries.forEach { rule.onNodeWithTag(EditorTags.emotionHeader(it)).performScrollTo().assertExists() }
    }

    @Test fun editTitleAndPersonaCounter() {
        show(ready(CharacterDraft(name = "ミク", persona = "あいう")).copy(id = 5))
        rule.onNodeWithText("キャラクターを編集").assertExists()
        rule.onNodeWithText("3 / 2000").assertExists()
    }

    @Test fun textFieldsReportInput() {
        show(ready())
        rule.onNodeWithTag(EditorTags.NAME).performTextInput("A")
        rule.onNodeWithTag(EditorTags.PERSONA).performTextInput("B")
        assertEquals(listOf("name:A", "persona:B"), calls.filter { it != "name:" }) // the stateless field echoes its unchanged value
    }

    @Test fun nameErrorIsShown() {
        show(ready { copy(nameError = true) })
        rule.onNodeWithText("表示名を1〜40文字で入力してください").assertExists()
    }

    private fun problemShows(p: ImportProblem, text: String) {
        show(ready { copy(modelProblem = p) })
        rule.onNodeWithText(text).performScrollTo().assertExists()
    }

    @Test fun noPmxProblem() = problemShows(ImportProblem.NO_PMX, "PMXファイルが見つかりません")
    @Test fun invalidPathProblem() = problemShows(ImportProblem.INVALID_PATH, "フォルダの構造が不正です")
    @Test fun ioProblem() = problemShows(ImportProblem.IO, "読み込みに失敗しました")
    @Test fun tooLargeProblem() = problemShows(ImportProblem.TOO_LARGE, "ファイルが大きすぎます")

    @Test fun modelButtonsAndBusyState() {
        show(ready(CharacterDraft(modelPmx = "/files/models/m1/a.pmx")))
        rule.onNodeWithText("読み込み済み：a.pmx").performScrollTo().assertExists()
        rule.onNodeWithText("PMXフォルダを選び直す").performScrollTo().performClick()
        rule.onNodeWithText("モデルを外す").performScrollTo().performClick()
        assertEquals(listOf("pickModel", "clearModel"), calls)
    }

    @Test fun busyDisablesPickersAndSave() {
        show(ready { copy(busy = EditorBusy.MODEL) })
        rule.onNodeWithText("PMXフォルダを選ぶ").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("VMDを追加").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("保存").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("読み込み中…").performScrollTo().assertExists()
    }

    @Test fun idleMotionsListWithRemove() {
        show(ready(CharacterDraft(idleVmds = listOf("/files/motions/t1-dance.vmd", "/files/motions/t2-walk.vmd"))))
        rule.onNodeWithText("dance.vmd").performScrollTo().assertExists()
        rule.onNodeWithContentDescription("walk.vmdを削除").performScrollTo().performClick()
        rule.onNodeWithText("VMDを追加").performScrollTo().performClick()
        assertEquals(listOf("removeIdle:/files/motions/t2-walk.vmd", "pickMotions"), calls)
    }

    @Test fun noIdleMotionsIsAllowedAndExplained() {
        show(ready())
        rule.onNodeWithText("待機モーションはありません").performScrollTo().assertExists()
    }

    @Test fun motionProblemNotVmd() {
        show(ready { copy(motionProblem = ImportProblem.NOT_VMD) })
        rule.onNodeWithText("VMDファイル（.vmd）のみ追加できます").performScrollTo().assertExists()
    }

    @Test fun emotionSectionsAreCollapsedUntilTapped() {
        val d = CharacterDraft(emotions = mapOf(Emotion.JOY to EmotionDraft(listOf(MorphRow(1, "笑い", 0.5f)))))
        show(ready(d))
        rule.onNodeWithText("喜び  モーフ1件・アクションなし").performScrollTo().assertExists()
        rule.onAllNodesWithText("モーフを追加").assertCountEquals(0)
        rule.onNodeWithTag(EditorTags.emotionHeader(Emotion.JOY)).performScrollTo().performClick()
        rule.onNodeWithTag(EditorTags.morphName(Emotion.JOY, 1)).performScrollTo().assertExists()
        rule.onNodeWithText("モーフを追加").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("addMorph:joy"), calls)
    }

    @Test fun morphRowCallbacksAndSliderValue() {
        val d = CharacterDraft(emotions = mapOf(Emotion.SAD to EmotionDraft(listOf(MorphRow(3, "悲", 0.25f)))))
        show(ready(d))
        rule.onNodeWithTag(EditorTags.emotionHeader(Emotion.SAD)).performScrollTo().performClick()
        rule.onNodeWithText("強さ 0.25").performScrollTo().assertExists()
        rule.onNodeWithTag(EditorTags.morphName(Emotion.SAD, 3)).performScrollTo().performTextInput("X")
        rule.onNodeWithTag(EditorTags.morphWeight(Emotion.SAD, 3)).performScrollTo().setProgress(0.75f)
        rule.onNodeWithContentDescription("モーフ行を削除").performScrollTo().performClick()
        assertEquals(listOf("morphName:sad:3:X悲", "morphWeight:sad:3:0.75", "removeMorph:sad:3"), calls)
    }

    @Test fun addMorphIsDisabledAtEightRows() {
        val rows = (1..8).map { MorphRow(it, "m$it", 1f) }
        show(ready(CharacterDraft(emotions = mapOf(Emotion.SHY to EmotionDraft(rows)))))
        rule.onNodeWithTag(EditorTags.emotionHeader(Emotion.SHY)).performScrollTo().performClick()
        rule.onNodeWithText("モーフを追加").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("1つの感情に設定できるモーフは8個までです").performScrollTo().assertExists()
    }

    @Test fun suggestionsFillTheMorphName() {
        val d = CharacterDraft(emotions = mapOf(Emotion.JOY to EmotionDraft(listOf(MorphRow(1, "", 1f)))))
        rule.setContent { CharacterEditorContent(ready(d).copy(morphNames = listOf("まばたき", "笑い")), cb) }
        rule.onNodeWithTag(EditorTags.emotionHeader(Emotion.JOY)).performScrollTo().performClick()
        rule.onNodeWithContentDescription("モデルのモーフ名の候補を表示").performScrollTo().performClick()
        rule.onNodeWithText("笑い").performClick()
        assertEquals(listOf("morphName:joy:1:笑い"), calls)
    }

    @Test fun noSuggestionButtonWithoutModelMorphs() {
        val d = CharacterDraft(emotions = mapOf(Emotion.JOY to EmotionDraft(listOf(MorphRow(1, "", 1f)))))
        show(ready(d))
        rule.onNodeWithTag(EditorTags.emotionHeader(Emotion.JOY)).performScrollTo().performClick()
        rule.onAllNodesWithText("候補").assertCountEquals(0)
    }

    @Test fun emotionActionPickAndClear() {
        val d = CharacterDraft(emotions = mapOf(Emotion.ANGRY to EmotionDraft(emptyList(), "/files/motions/t1-punch.vmd")))
        show(ready(d))
        rule.onNodeWithText("怒り  モーフ0件・アクションあり").performScrollTo().performClick()
        rule.onNodeWithText("アクション: punch.vmd").performScrollTo().assertExists()
        rule.onNodeWithText("アクションVMDを選ぶ").performScrollTo().performClick()
        rule.onNodeWithText("アクションを外す").performScrollTo().performClick()
        assertEquals(listOf("pickAction:angry", "clearAction:angry"), calls)
    }

    @Test fun transformSlidersHaveLabelsRangesAndCallbacks() {
        show(ready(CharacterDraft(x = 0.5f, y = -0.25f, scale = 1.5f, rotYDeg = 45f)))
        rule.onNodeWithText("横位置 0.50").performScrollTo().assertExists()
        rule.onNodeWithText("縦位置 -0.25").performScrollTo().assertExists()
        rule.onNodeWithText("拡大 1.50").performScrollTo().assertExists()
        rule.onNodeWithText("回転 45°").performScrollTo().assertExists()
        rule.onNodeWithTag(EditorTags.SLIDER_X).performScrollTo().setProgress(0.2f)
        rule.onNodeWithTag(EditorTags.SLIDER_Y).performScrollTo().setProgress(-0.2f)
        rule.onNodeWithTag(EditorTags.SLIDER_SCALE).performScrollTo().setProgress(2f)
        rule.onNodeWithTag(EditorTags.SLIDER_ROT).performScrollTo().setProgress(-90f)
        rule.onNodeWithText("初期値に戻す").performScrollTo().performClick()
        assertEquals(listOf("x:0.2", "y:-0.2", "scale:2.0", "rot:-90.0", "reset"), calls)
    }

    @Test fun saveAndBack() {
        show(ready(CharacterDraft(name = "A")))
        rule.onNodeWithText("保存").performScrollTo().performClick()
        rule.onNodeWithContentDescription("戻る").performClick()
        assertEquals(listOf("save", "back"), calls)
    }

    @Test fun saveFailureIsAFixedString() {
        show(ready { copy(saveFailed = true) })
        rule.onNodeWithText("保存に失敗しました").performScrollTo().assertExists()
    }

    @Test fun discardDialog() {
        show(ready { copy(confirmDiscard = true) })
        rule.onNodeWithText("変更を破棄しますか？").assertExists()
        rule.onNodeWithText("編集を続ける").performClick()
        rule.onNodeWithText("破棄").performClick()
        assertEquals(listOf("keep", "discard"), calls)
    }

    @Test fun loadFailedShowsOnlyTheMessage() {
        show(CharacterEditorState(loading = false, loadFailed = true))
        rule.onNodeWithText("キャラクターを読み込めませんでした").assertExists()
        rule.onAllNodesWithText("保存").assertCountEquals(0)
    }

    @Test fun exportButtonIsShownAndAsksForConfirmation() {
        show(ready())
        rule.onNodeWithTag(EditorTags.EXPORT).performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("requestExport"), calls)
    }

    @Test fun exportButtonIsDisabledWhileExportingOrBusy() {
        show(ready { copy(busy = EditorBusy.EXPORTING) })
        rule.onNodeWithTag(EditorTags.EXPORT).performScrollTo().assertIsNotEnabled()
    }

    @Test fun confirmDialogShowsTheTermsReminder() {
        show(ready { copy(confirmExport = true) })
        rule.onNodeWithText("カードを書き出しますか？").assertExists()
        rule.onNodeWithText("モデルやモーションの利用規約を確認し", substring = true).assertExists()
        rule.onNodeWithText("書き出す").performClick()
        assertEquals(listOf("confirmExport"), calls)
    }

    @Test fun exportingShowsAProgressText() {
        show(ready { copy(busy = EditorBusy.EXPORTING) })
        rule.onNodeWithText("書き出し中…").performScrollTo().assertExists()
    }

    @Test fun anExportProblemIsShownAsAFixedText() {
        show(ready { copy(exportProblem = CardProblem.TOO_LARGE) })
        rule.onNodeWithText("サイズが大きすぎます").performScrollTo().assertExists()
    }
}
