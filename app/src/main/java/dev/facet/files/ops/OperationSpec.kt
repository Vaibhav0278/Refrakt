package dev.facet.files.ops

import dev.facet.files.storage.Storage
import org.json.JSONArray
import org.json.JSONObject

enum class OperationType { COPY, MOVE, DELETE, COMPRESS, EXTRACT, SYNC }

/**
 * What the user asked for. [dest] is the folder for copy, move and extract, the
 * archive to create for compress, and empty for delete. For sync, [sources] is
 * the source folder followed by the engine's items, and [dest] the other folder.
 */
data class OperationSpec(
    val id: String,
    val type: OperationType,
    val sources: List<String>,
    val dest: String = "",
    val conflict: Int = 0,
) {
    val title: String
        get() = when (type) {
            OperationType.COPY -> "Copy"
            OperationType.MOVE -> "Move"
            OperationType.DELETE -> "Delete"
            OperationType.COMPRESS -> "Compress"
            OperationType.EXTRACT -> "Extract"
            OperationType.SYNC -> "Sync"
        }

    val detail: String
        get() {
            val what = sources.singleOrNull()?.let { Storage.label(it) } ?: "${sources.size} items"
            return when (type) {
                OperationType.DELETE -> what
                OperationType.SYNC ->
                    "${sources.size - 1} items from ${Storage.label(sources.first())} to ${Storage.label(dest)}"
                OperationType.COMPRESS -> "$what into ${Storage.label(dest)}"
                else -> "$what to ${Storage.label(dest)}"
            }
        }

    fun toJson(): String = JSONObject()
        .put("id", id)
        .put("type", type.name)
        .put("sources", JSONArray(sources))
        .put("dest", dest)
        .put("conflict", conflict)
        .toString()

    companion object {
        fun fromJson(text: String): OperationSpec {
            val json = JSONObject(text)
            val sources = json.getJSONArray("sources")
            return OperationSpec(
                json.getString("id"),
                OperationType.valueOf(json.getString("type")),
                List(sources.length()) { sources.getString(it) },
                json.getString("dest"),
                json.getInt("conflict"),
            )
        }
    }
}
