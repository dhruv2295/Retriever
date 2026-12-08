package app.retriever.viewer

import android.content.ClipData
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import app.retriever.R
import app.retriever.core.Words
import kotlinx.coroutines.CancellationException

/**
 * Find in a document or PDF: a focused field under the viewer's bar, [placeholder] while empty. The keyboard's Search
 * hides the keyboard and calls [onSearch]; the close button [onClose].
 */
@Composable
internal fun FindField(
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    onSearch: () -> Unit = {},
) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { focus.requestFocus() }
    Surface(modifier, tonalElevation = 2.dp) {
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).focusRequester(focus),
            placeholder = { Text(placeholder) },
            leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
            trailingIcon = {
                IconButton(onClick = onClose) { Icon(painterResource(R.drawable.ic_close), contentDescription = Words.strings.clearSearch) }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = {
                keyboard?.hide()
                onSearch()
            }),
        )
    }
}

/** A clipboard entry crosses a binder call, which fails past about a megabyte; a longer text copies its start. */
private const val COPY_CHARS = 200_000

/** Puts [text] (its start, past [COPY_CHARS]) on the clipboard as [label], and says in [snackbar] whether it worked. */
internal suspend fun copyText(clipboard: Clipboard, label: String, text: String, snackbar: SnackbarHostState) {
    val said = try {
        clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(label, text.take(COPY_CHARS))))
        Words.strings.textCopied
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        Words.strings.couldntFinishThat
    }
    snackbar.showSnackbar(said)
}
