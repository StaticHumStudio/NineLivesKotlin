package com.ninelivesaudio.app.ui.downloads

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemoveDownloadDialogTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private var confirmed = 0
    private var dismissed = 0

    /** The caller keeps the dialog up here, as it is for the moment before it closes. */
    private fun show() = composeTestRule.setContent {
        RemoveDownloadDialog(bookTitle = "Alpha", onConfirm = { confirmed++ }, onDismiss = { dismissed++ })
    }

    @Test
    fun cancelRemovesNothing() {
        show()
        composeTestRule.onNodeWithText(RemoveDownloadCopy.body("Alpha")).assertExists()
        composeTestRule.onNodeWithText(RemoveDownloadCopy.CANCEL).performClick()
        composeTestRule.runOnIdle { assertEquals(0 to 1, confirmed to dismissed) }
    }

    @Test
    fun aDoubleTapOnRemoveConfirmsOnce() {
        show()
        val remove = composeTestRule.onNodeWithText(RemoveDownloadCopy.CONFIRM)
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        composeTestRule.runOnUiThread { remove(); remove() }
        composeTestRule.runOnIdle { assertEquals(1 to 0, confirmed to dismissed) }
    }
}
