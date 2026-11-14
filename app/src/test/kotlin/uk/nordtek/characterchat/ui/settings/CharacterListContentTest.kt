package uk.nordtek.characterchat.ui.settings

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CharacterListContentTest {
    @get:Rule val rule = createComposeRule()
    private val calls = mutableListOf<String>()
    private val cb = CharacterListCallbacks(
        onBack = { calls += "back" },
        onNew = { calls += "new" },
        onEdit = { calls += "edit:$it" },
        onSelect = { calls += "select:$it" },
        onRequestDelete = { calls += "askDelete:$it" },
        onConfirmDelete = { calls += "delete" },
        onDismissDelete = { calls += "cancelDelete" },
        onImportCard = { calls += "importCard" },
    )

    private fun show(state: CharacterListState) = rule.setContent { CharacterListContent(state, cb) }

    @Test fun emptyStateAndNewButton() {
        show(CharacterListState(loaded = true))
        rule.onNodeWithText("キャラクターがいません。「新しいキャラクター」から作成できます。").assertExists()
        rule.onNodeWithText("新しいキャラクター").performClick()
        assertEquals(listOf("new"), calls)
    }

    @Test fun nothingIsShownBeforeLoading() {
        show(CharacterListState(loaded = false))
        rule.onAllNodesWithText("キャラクターがいません。「新しいキャラクター」から作成できます。").assertCountEquals(0)
    }

    @Test fun cardsShowNameModelStatusAndPersona() {
        show(
            CharacterListState(
                loaded = true,
                characters = listOf(sampleCharacter(1, "ミク", model = "/m.pmx", persona = "明るい口調"), sampleCharacter(2, "リン", model = null, persona = "")),
            ),
        )
        rule.onNodeWithText("ミク").assertExists()
        rule.onNodeWithText("読み込み済み").assertExists()
        rule.onNodeWithText("明るい口調").assertExists()
        rule.onNodeWithText("リン").assertExists()
        rule.onNodeWithText("モデル未設定").assertExists()
        rule.onNodeWithText("（性格・口調なし）").assertExists()
    }

    @Test fun selectedCharacterIsMarkedAndCannotBeSelectedAgain() {
        show(CharacterListState(loaded = true, characters = listOf(sampleCharacter(1, "ミク"), sampleCharacter(2, "リン")), selectedId = 1))
        rule.onNodeWithText("使用中").assertExists()
        rule.onAllNodesWithText("選択")[0].assertIsNotEnabled()
        rule.onAllNodesWithText("選択")[1].assertIsEnabled().performClick()
        assertEquals(listOf("select:2"), calls)
    }

    @Test fun editAndDeleteButtonsReportTheId() {
        show(CharacterListState(loaded = true, characters = listOf(sampleCharacter(1), sampleCharacter(2))))
        rule.onAllNodesWithText("編集")[1].performClick()
        rule.onAllNodesWithText("削除")[0].performClick()
        assertEquals(listOf("edit:2", "askDelete:1"), calls)
    }

    @Test fun deleteDialogConfirmsAndCancels() {
        show(CharacterListState(loaded = true, characters = listOf(sampleCharacter(1, "ミク")), confirmDelete = 1L to "ミク"))
        rule.onNodeWithText("「ミク」を削除しますか？").assertExists()
        rule.onNodeWithText("読み込んだモデルとモーションのファイルも削除されます。会話履歴は残ります。").assertExists()
        rule.onNodeWithText("キャンセル").performClick()
        rule.onAllNodesWithText("削除")[1].performClick() // [0] is the card button, [1] the dialog button
        assertEquals(listOf("cancelDelete", "delete"), calls)
    }

    @Test fun failureNoticeIsFixedText() {
        show(CharacterListState(loaded = true, characters = listOf(sampleCharacter(1)), actionFailed = true))
        rule.onNodeWithText("操作に失敗しました").assertExists()
    }

    @Test fun importButtonIsShownInTheEmptyStateToo() {
        show(CharacterListState(loaded = true))
        rule.onNodeWithText("カードを取り込む").performClick()
        assertEquals(listOf("importCard"), calls)
    }

    @Test fun importButtonIsShownNextToTheCharacters() {
        show(CharacterListState(loaded = true, characters = listOf(sampleCharacter(1))))
        rule.onNodeWithText("カードを取り込む").assertIsEnabled()
    }

    @Test fun importingShowsAProgressText() {
        show(CharacterListState(loaded = true, importing = true))
        rule.onNodeWithText("取り込み中…").assertExists()
    }

    @Test fun importProblemIsShownAsAFixedText() {
        show(CharacterListState(loaded = true, importProblem = CardProblem.NOT_A_CARD))
        rule.onNodeWithText("キャラクターカードではありません").assertExists()
    }
}
