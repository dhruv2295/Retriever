package app.retriever.files

import android.app.Activity
import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.DocumentsContract
import app.retriever.core.SourceFile

/**
 * Another app asking for a file (attach, upload: GET_CONTENT or PICK). A tap on a file of a type it takes sends the file
 * back instead of opening it; with [multiple], the selection's Choose sends several.
 */
class Picking(private val types: List<String>, val multiple: Boolean) {
    fun accepts(mime: String) = types.any {
        it == "*/*" || it.equals(mime, ignoreCase = true) || (it.endsWith("/*") && mime.startsWith(it.dropLast(1), ignoreCase = true))
    }

    /** Sends [files] it takes to the asking app as Retriever's picker addresses ([PickerProvider]); false when it takes none. */
    fun send(activity: Activity, files: List<SourceFile>): Boolean {
        val uris = files.filter { accepts(it.mime) }.map { DocumentsContract.buildDocumentUri("${activity.packageName}.documents", it.uri) }
        if (uris.isEmpty()) return false
        // Both: a caller that allowed several reads the clip, an older one only the data.
        val clip = ClipData.newRawUri("", uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        val result = Intent().setData(uris.first()).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = clip }
        activity.setResult(Activity.RESULT_OK, result)
        activity.finish()
        return true
    }

    companion object {
        fun of(intent: Intent, resolver: ContentResolver): Picking? {
            if (intent.action != Intent.ACTION_GET_CONTENT && intent.action != Intent.ACTION_PICK) return null
            // PICK may name a MediaStore collection instead of a type.
            val asked = intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.filterNotNull()?.takeIf { it.isNotEmpty() }
                ?: listOf(intent.resolveType(resolver) ?: "*/*")
            val types = asked.map {
                when (it) {
                    "vnd.android.cursor.dir/image" -> "image/*"
                    "vnd.android.cursor.dir/video" -> "video/*"
                    else -> it
                }
            }
            return Picking(types, intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
        }
    }
}

/** The activity [this] context belongs to; null for an application context. */
internal tailrec fun Context.activity(): Activity? = this as? Activity ?: (this as? ContextWrapper)?.baseContext?.activity()
