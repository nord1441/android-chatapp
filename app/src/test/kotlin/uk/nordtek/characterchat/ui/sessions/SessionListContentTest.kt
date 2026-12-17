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

    /** The second level: [items] of the one group that is selected. */
    private fun opened(items: List<SessionItem>, confirmDeleteId: Long? = null, groupName: String? = "Miku") = SessionListState(
        loaded = true, items = items, confirmDeleteId = confirmDeleteId, selected = GroupKey(null),
        groups = listOf(CharacterGroup(GroupKey(null), groupName, items.size, "最終T")),
    )

    private fun show(state: SessionListState, cb: SessionListCallbacks = SessionListCallbacks()) =
        rule.setContent { SessionListContent(state, cb) }

    @Test fun rowsShowTitleCharacterMarkers() {
        show(opened(listOf(item(1, notion = true, current = true), item(2, title = " "))))
        rule.onNodeWithText("話1").assertExists()
        rule.onNodeWithText("Notion記録あり").assertExists()
        rule.onNodeWithText("表示中の会話").assertExists()
        rule.onNodeWithText("（無題）").assertExists()
    }

    @Test fun branchShowsMark() {
        show(opened(listOf(item(1).copy(isBranch = true), item(2))))
        rule.onAllNodesWithText("（分岐）").assertCountEquals(1)
    }

    @Test fun emptyState() {
        show(SessionListState(loaded = true))
        rule.onNodeWithText("まだ会話がありません").assertExists()
    }

    @Test fun tapResumesAndLongPressAsksToDelete() {
        val got = mutableListOf<String>()
        show(
            opened(listOf(item(5))),
            SessionListCallbacks(onResume = { got += "r$it" }, onRequestDelete = { got += "d$it" }),
        )
        rule.onNodeWithText("話5").performClick()
        rule.onNodeWithText("話5").performTouchInput { longClick() }
        assertEquals(listOf("r5", "d5"), got)
    }

    @Test fun overflowMenuDeletes() {
        val got = mutableListOf<Long>()
        show(opened(listOf(item(7))), SessionListCallbacks(onRequestDelete = { got += it }))
        rule.onNodeWithContentDescription("話7の操作メニュー").performClick()
        rule.onNodeWithText("削除").performClick()
        assertEquals(listOf(7L), got)
    }

    @Test fun deletedCharacterRowIsLabelledAndNotResumable() {
        val got = mutableListOf<Long>()
        show(opened(listOf(item(3, name = null)), groupName = null), SessionListCallbacks(onResume = { got += it }))
        rule.onAllNodesWithText("（削除されたキャラクター）").assertCountEquals(2) // the screen title and the row
        rule.onNodeWithText("キャラクターが削除されているため", substring = true).assertExists()
        rule.onNodeWithText("話3").performClick()
        assertEquals(emptyList<Long>(), got)
    }

    @Test fun confirmDialogTextAndButtons() {
        var ok = 0; var no = 0
        show(
            opened(listOf(item(1)), confirmDeleteId = 1),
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

    private fun group(id: Long?, name: String?, count: Int) = CharacterGroup(GroupKey(id), name, count, "最終T$id")

    @Test fun groupListShowsNameAndCountAndNoSessionRows() {
        show(SessionListState(loaded = true, items = listOf(item(1)), groups = listOf(group(1, "Miku", 3), group(2, "Rin", 1))))
        rule.onNodeWithText("Miku").assertExists()
        rule.onNodeWithText("3件").assertExists()
        rule.onNodeWithText("Rin").assertExists()
        rule.onNodeWithText("話1").assertDoesNotExist()
    }

    @Test fun deletedCharacterGroupIsLabelled() {
        show(SessionListState(loaded = true, groups = listOf(group(null, null, 2))))
        rule.onNodeWithText("（削除されたキャラクター）").assertExists()
    }

    @Test fun clickingAGroupCallsOnSelectGroup() {
        val got = mutableListOf<GroupKey>()
        show(SessionListState(loaded = true, groups = listOf(group(1, "Miku", 3))), SessionListCallbacks(onSelectGroup = { got += it }))
        rule.onNodeWithText("Miku").performClick()
        assertEquals(listOf(GroupKey(1)), got)
    }

    @Test fun openedGroupTitlesTheScreenWithTheCharacterName() {
        show(opened(listOf(item(1)), groupName = "Zed"))
        rule.onNodeWithText("Zed").assertExists()
        rule.onNodeWithText("会話履歴").assertDoesNotExist()
    }

    @Test fun groupListKeepsTheDefaultTitle() {
        show(SessionListState(loaded = true, groups = listOf(group(1, "Miku", 1))))
        rule.onNodeWithText("会話履歴").assertExists()
    }

    @Test fun emptyStateShownWhenThereAreNoGroups() {
        show(SessionListState(loaded = true, items = emptyList(), groups = emptyList()))
        rule.onNodeWithText("まだ会話がありません").assertExists()
    }

    @Test fun backArrowCallsOnBackInBothLevels() {
        var b = 0
        val cb = SessionListCallbacks(onBack = { b++ })
        show(opened(listOf(item(1))), cb)
        rule.onNodeWithContentDescription("戻る").performClick()
        assertEquals(1, b)
    }
}
