package app.retriever.files

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.widget.Toast
import androidx.core.net.toUri
import androidx.print.PrintHelper
import app.retriever.core.SourceFile
import app.retriever.core.Words
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException

/** Whether [print] takes this file: a photo, or a PDF the printer takes as it is. */
internal fun printable(mime: String) = mime.startsWith("image/") || mime == "application/pdf"

/** The system's print dialog for a photo (the Print library fits it to the page) or a PDF (sent unchanged). */
internal fun print(context: Context, file: SourceFile) {
    val activity = context.activity() ?: return
    val uri = file.uri.toUri()
    try {
        if (file.mime.startsWith("image/")) {
            PrintHelper(activity).apply { scaleMode = PrintHelper.SCALE_MODE_FIT }.printBitmap(file.name, uri)
        } else {
            activity.getSystemService(PrintManager::class.java).print(file.name, PdfAsIs(activity.contentResolver, uri, file.name), null)
        }
    } catch (_: FileNotFoundException) {
        Toast.makeText(activity, Words.strings.couldntOpenFile, Toast.LENGTH_SHORT).show()
    }
}

/** A PDF needs no layout: the file is the print job, copied off the main thread. */
private class PdfAsIs(private val resolver: ContentResolver, private val uri: Uri, private val name: String) : PrintDocumentAdapter() {
    private val scope = MainScope()

    override fun onLayout(
        oldAttributes: PrintAttributes?,
        newAttributes: PrintAttributes,
        cancellationSignal: CancellationSignal?,
        callback: LayoutResultCallback,
        extras: Bundle?,
    ) {
        if (cancellationSignal?.isCanceled == true) return callback.onLayoutCancelled()
        val info = PrintDocumentInfo.Builder(name).setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).build()
        callback.onLayoutFinished(info, oldAttributes != newAttributes)
    }

    override fun onWrite(
        pages: Array<out PageRange>,
        destination: ParcelFileDescriptor,
        cancellationSignal: CancellationSignal?,
        callback: WriteResultCallback,
    ) {
        val job = scope.launch {
            val copied = withContext(Dispatchers.IO) {
                try {
                    resolver.openInputStream(uri)?.use { input -> FileOutputStream(destination.fileDescriptor).use { input.copyTo(it) } } != null
                } catch (_: IOException) {
                    false
                }
            }
            if (copied) callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES)) else callback.onWriteFailed(Words.strings.couldntOpenFile)
        }
        cancellationSignal?.setOnCancelListener {
            job.cancel()
            callback.onWriteCancelled()
        }
    }

    override fun onFinish() = scope.cancel()
}
