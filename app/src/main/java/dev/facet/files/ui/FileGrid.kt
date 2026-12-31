@file:OptIn(ExperimentalFoundationApi::class)

package dev.facet.files.ui

import android.graphics.Bitmap
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Podcasts
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.facet.files.core.Entry
import dev.facet.files.core.FileKind
import dev.facet.files.core.formatSize
import dev.facet.files.core.kind
import dev.facet.files.storage.Storage
import java.text.DateFormat
import java.util.Date

@Composable
fun FileGrid(
    entries: List<Entry>,
    selection: Set<String> = emptySet(),
    grid: Boolean = false,
    highlight: String? = null,
    roots: Set<String> = emptySet(),
    state: LazyGridState = rememberLazyGridState(),
    subtitle: (Entry) -> String = ::describe,
    onClick: (Entry) -> Unit,
    onLongClick: (Entry) -> Unit = {},
) {
    val scale = LocalAppearance.current.iconScale
    LazyVerticalGrid(
        columns = if (grid) GridCells.Adaptive(104.dp * scale) else GridCells.Fixed(1),
        state = state,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 96.dp),
    ) {
        items(entries, key = { it.path }) { entry ->
            val selected = entry.path in selection
            val highlighted = entry.path == highlight
            val background = when {
                selected -> MaterialTheme.colorScheme.secondaryContainer
                highlighted -> MaterialTheme.colorScheme.primaryContainer
                else -> MaterialTheme.colorScheme.surface
            }
            val outline =
                if (highlighted) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp))
                else Modifier
            val badge = folderBadge(entry, roots)
            val clicks = Modifier
                .dropTarget(entry.path.takeIf { entry.isDir })
                .combinedClickable(onClick = { onClick(entry) }, onLongClick = { onLongClick(entry) })
            if (grid) {
                Column(
                    clicks.background(background).then(outline).padding(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    EntryIcon(entry, 84.dp * scale, selected, badge)
                    Text(
                        entry.label,
                        Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                ListItem(
                    modifier = clicks.then(outline),
                    colors = ListItemDefaults.colors(containerColor = background),
                    leadingContent = { EntryIcon(entry, 52.dp * scale, selected, badge) },
                    headlineContent = { Text(entry.label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    supportingContent = { Text(subtitle(entry), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
            }
        }
    }
}

fun formatDate(millis: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))

fun describe(entry: Entry): String =
    if (entry.isDir) formatDate(entry.modified) else "${formatSize(entry.size)} · ${formatDate(entry.modified)}"

@Composable
internal fun EntryIcon(entry: Entry, size: Dp, selected: Boolean, badge: ImageVector?) {
    val context = LocalContext.current
    val preview by produceState<Bitmap?>(null, entry.path, entry.modified, entry.size) {
        value = thumbnail(context, entry)
    }
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        val image = preview
        when {
            selected -> Icon(Icons.Rounded.CheckCircle, "Selected", Modifier.fillMaxSize(), MaterialTheme.colorScheme.primary)
            image != null -> {
                // Pages and app icons are shown whole; photos and video fill the square.
                val whole = entry.kind == FileKind.PDF || entry.kind == FileKind.APK
                Image(
                    image.asImageBitmap(),
                    null,
                    Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp)),
                    contentScale = if (whole) ContentScale.Fit else ContentScale.Crop,
                )
                if (entry.kind == FileKind.VIDEO) {
                    Icon(Icons.Rounded.PlayCircle, null, Modifier.size(size * 0.45f), Color.White)
                }
            }
            entry.isDir -> FolderArt(size, badge)
            else -> Icon(
                when (entry.kind) {
                    FileKind.FOLDER -> Icons.Rounded.Folder
                    FileKind.IMAGE -> Icons.Rounded.Image
                    FileKind.VIDEO -> Icons.Rounded.Movie
                    FileKind.AUDIO -> Icons.Rounded.MusicNote
                    FileKind.TEXT -> Icons.Rounded.Description
                    FileKind.ARCHIVE -> Icons.Rounded.FolderZip
                    FileKind.APK -> Icons.Rounded.Android
                    FileKind.PDF -> Icons.Rounded.PictureAsPdf
                    FileKind.OTHER -> Icons.AutoMirrored.Rounded.InsertDriveFile
                },
                null,
                Modifier.fillMaxSize(0.85f),
                when (entry.kind) {
                    FileKind.FOLDER -> MaterialTheme.colorScheme.primary
                    FileKind.IMAGE -> Accent.green
                    FileKind.VIDEO -> Accent.red
                    FileKind.AUDIO -> Accent.purple
                    FileKind.TEXT -> Accent.blue
                    FileKind.ARCHIVE -> Accent.amber
                    FileKind.APK -> Accent.teal
                    FileKind.PDF -> Accent.red
                    FileKind.OTHER -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

private val standardFolders: Map<String, ImageVector> = mapOf(
    "Download" to Icons.Rounded.Download,
    "DCIM" to Icons.Rounded.PhotoCamera,
    "Pictures" to Icons.Rounded.Image,
    "Documents" to Icons.Rounded.Description,
    "Music" to Icons.Rounded.MusicNote,
    "Movies" to Icons.Rounded.Movie,
    "Android" to Icons.Rounded.Android,
    "Alarms" to Icons.Rounded.Alarm,
    "Notifications" to Icons.Rounded.Notifications,
    "Ringtones" to Icons.Rounded.NotificationsActive,
    "Podcasts" to Icons.Rounded.Podcasts,
    "Audiobooks" to Icons.Rounded.Headphones,
    "Recordings" to Icons.Rounded.Mic,
)

/** Only Android's own folders at the top of a storage volume get a badge. */
internal fun folderBadge(entry: Entry, roots: Set<String>): ImageVector? =
    if (entry.isDir && Storage.parent(entry.path) in roots) standardFolders[entry.name] else null
