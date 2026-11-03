package uk.nordtek.characterchat.ui.sessions

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SessionListContentTest {
    @get:Rule val rule = createComposeRule()

    private fun item(id: Long, title: String = "話$id", name: String? = "Miku", notion: Boolean = false, current: Boolean = false) =
        SessionItem(id, title, name, "開始T", "最終T", notion, current)

    private fun show(state: SessionListState, cb: SessionListCallbacks = SessionListCallbacks()) =
        rule.setContent { SessionListContent(state, cb) }

    @Test fun rowsShowTitleCharacterMarkers() {
        show(SessionListState(loaded = true, items = listOf(item(1, notion = true, current = true), item(2, title = " "))))
        rule.onNodeWithText("話1").assertExists()
        rule.onNodeWithText("Notion記録あり").assertExists()
        rule.onNodeWithText("表示中の会話").assertExists()
        rule.onNodeWithText("（無題）").assertExists()
    }

    @Test fun branchShowsMark() {
        show(SessionListState(loaded = true, items = listOf(item(1).copy(isBranch = true), item(2))))
        rule.onAllNodesWithText("（分岐）").assertCountEquals(1)
    }

    @Test fun emptyState() {
        show(SessionListState(loaded = true))
        rule.onNodeWithText("まだ会話がありません").assertExists()
    }

    @Test fun tapResumesAndLongPressAsksToDelete() {
        val got = mutableListOf<String>()
        show(
            SessionListState(loaded = true, items = listOf(item(5))),
            SessionListCallbacks(onResume = { got += "r$it" }, onRequestDelete = { got += "d$it" }),
        )
        rule.onNodeWithText("話5").performClick()
        rule.onNodeWithText("話5").performTouchInput { longClick() }
        assertEquals(listOf("r5", "d5"), got)
    }

    @Test fun overflowMenuDeletes() {
        val got = mutableListOf<Long>()
        show(SessionListState(loaded = true, items = listOf(item(7))), SessionListCallbacks(onRequestDelete = { got += it }))
        rule.onNodeWithContentDescription("話7の操作メニュー").performClick()
        rule.onNodeWithText("削除").performClick()
        assertEquals(listOf(7L), got)
    }

    @Test fun deletedCharacterRowIsLabelledAndNotResumable() {
        val got = mutableListOf<Long>()
        show(SessionListState(loaded = true, items = listOf(item(3, name = null))), SessionListCallbacks(onResume = { got += it }))
        rule.onNodeWithText("（削除されたキャラクター）").assertExists()
        rule.onNodeWithText("キャラクターが削除されているため", substring = true).assertExists()
        rule.onNodeWithText("話3").performClick()
        assertEquals(emptyList<Long>(), got)
    }

    @Test fun confirmDialogTextAndButtons() {
        var ok = 0; var no = 0
        show(
            SessionListState(loaded = true, items = listOf(item(1)), confirmDeleteId = 1),
            SessionListCallbacks(onConfirmDelete = { ok++ }, onDismissDelete = { no++ }),
        )
        rule.onNodeWithText("この端末の会話履歴を削除します。Notionに記録したページは削除されません。").assertExists()
        rule.onNodeWithText("キャンセル").performClick()
        assertEquals(1, no)
    }

    @Test fun newConversationAndBack() {
        var n = 0; var b = 0
        show(SessionListState(loaded = true), SessionListCallbacks(onNew = { n++ }, onBack = { b++ }))
        rule.onNodeWithText("新しい会話").performClick()
        rule.onNodeWithContentDescription("戻る").performClick()
        assertEquals(1, n); assertEquals(1, b)
    }
}
