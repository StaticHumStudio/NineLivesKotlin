package com.ninelivesaudio.app.ui.downloads

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.ninelivesaudio.app.ui.theme.NineLivesTheme

/** Removing a download deletes files, so its words are the same in every copy style. */
internal object RemoveDownloadCopy {
    const val ACTION = "Remove download"
    const val TITLE = "Remove download?"
    const val CONFIRM = "Remove"
    const val CANCEL = "Cancel"

    /** True as written: the delete touches the files, the download rows and the book's local copy columns only. */
    fun body(bookTitle: String): String =
        "This deletes the downloaded files for ${named(bookTitle)} from this device. " +
            "Your place in the book is kept."

    /** For the icon on a Downloads card, where every card has the same one. */
    fun iconLabel(bookTitle: String): String = "$ACTION for ${named(bookTitle)}"

    private fun named(bookTitle: String): String =
        if (bookTitle.isBlank()) "this book" else "\"$bookTitle\""
}

/** Asked before a download is removed, on the book page and in Downloads. */
@Composable
internal fun RemoveDownloadDialog(
    bookTitle: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    // A double tap lands twice before the dialog is gone.
    var answered by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(RemoveDownloadCopy.TITLE) },
        text = {
            Text(
                text = RemoveDownloadCopy.body(bookTitle),
                // A long title at a large text size is taller than the dialog.
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = {
            TextButton(onClick = {
                if (!answered) {
                    answered = true
                    onConfirm()
                }
            }) {
                Text(RemoveDownloadCopy.CONFIRM, color = NineLivesTheme.colors.archiveError)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(RemoveDownloadCopy.CANCEL) }
        },
        containerColor = NineLivesTheme.colors.archiveVoidSurface,
    )
}
