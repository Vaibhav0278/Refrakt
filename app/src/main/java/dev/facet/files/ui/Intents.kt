package dev.facet.files.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import dev.facet.files.core.Entry
import java.io.File

private fun uri(context: Context, entry: Entry): Uri =
    FileProvider.getUriForFile(context, "${context.packageName}.files", File(entry.path))

private fun mime(entry: Entry): String =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(entry.extension)
        ?: if (entry.extension == "apk") "application/vnd.android.package-archive" else "*/*"

/** Returns an error message, or null on success. */
fun openExternally(context: Context, entry: Entry): String? = launch(context) {
    Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri(context, entry), mime(entry))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}

fun share(context: Context, entries: List<Entry>): String? = launch(context) {
    val uris = ArrayList(entries.map { uri(context, it) })
    val types = entries.map(::mime).distinct()
    val send = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
    }
    send.type = types.singleOrNull() ?: "*/*"
    // ClipData carries the read grant through the chooser.
    send.clipData = ClipData.newRawUri("files", uris[0]).apply {
        uris.drop(1).forEach { addItem(ClipData.Item(it)) }
    }
    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    Intent.createChooser(send, "Share")
}

private fun launch(context: Context, intent: () -> Intent): String? = try {
    context.startActivity(intent())
    null
} catch (e: ActivityNotFoundException) {
    "No app can open this"
} catch (e: IllegalArgumentException) {
    "This file cannot be shared"
} catch (e: SecurityException) {
    "Android blocked opening this file"
}
