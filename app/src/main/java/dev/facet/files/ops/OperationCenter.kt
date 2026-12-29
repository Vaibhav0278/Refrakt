package dev.facet.files.ops

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.facet.files.core.Durable
import dev.facet.files.core.Native
import dev.facet.files.storage.Storage
import java.io.File
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Status { QUEUED, RUNNING, PAUSED, INTERRUPTED, FAILED }

class Operation(val spec: OperationSpec, initial: Status) {
    var status by mutableStateOf(initial)
    var done by mutableStateOf(0L)
    var total by mutableStateOf(0L)
    var items by mutableStateOf(0L)
    var error by mutableStateOf<String?>(null)

    /** The native job while running, otherwise 0. */
    var job = 0L
    var cancelRequested = false

    val active get() = status == Status.QUEUED || status == Status.RUNNING || status == Status.PAUSED
}

data class Completion(val message: String, val success: Boolean)

/**
 * The queue of file operations. One runs at a time, in this process, kept alive
 * by [OperationService]. Each is saved to disk until it succeeds or is thrown
 * away. Everything here is called on the main thread.
 */
object OperationCenter {
    val operations = mutableStateListOf<Operation>()
    /** The latest finished operation, until the UI has shown it. */
    var completion by mutableStateOf<Completion?>(null)

    private val scope = MainScope()
    private var worker: Job? = null
    private var context: Context? = null
    private var serviceStarting = false
    private var serviceActive = false
    private lateinit var folder: File

    fun init(appContext: Context) {
        if (context != null) return
        context = appContext.applicationContext
        folder = File(appContext.filesDir, "operations").apply { mkdirs() }
        // Anything still on disk was cut off when the process last ended. It is
        // not restarted until the user says so: files may have changed since.
        folder.listFiles { file -> file.extension == "json" }.orEmpty().sortedBy { it.name }.forEach { file ->
            try {
                operations.add(Operation(OperationSpec.fromJson(file.readText()), Status.INTERRUPTED))
            } catch (e: Exception) {
                file.delete()
            }
        }
    }

    private fun specFile(id: String) = File(folder, "$id.json")
    private fun recordFile(id: String) = File(folder, "$id.log")

    fun enqueue(type: OperationType, sources: List<String>, dest: String = "", conflict: Int = 0) {
        val id = "${System.currentTimeMillis()}x${(1000..9999).random()}"
        val spec = OperationSpec(id, type, sources, dest, conflict)
        try {
            Durable.replace(specFile(id), File(folder, "$id.tmp"), spec.toJson().toByteArray())
        } catch (e: Exception) {
            completion = Completion("Could not save the operation: ${e.message}", false)
            return
        }
        operations.add(Operation(spec, Status.QUEUED))
        start()
    }

    fun pause(operation: Operation) {
        if (operation.status != Status.RUNNING && operation.status != Status.QUEUED) return
        operation.status = Status.PAUSED
        if (operation.job != 0L) Native.jobPause(operation.job, true)
    }

    /** Continues a paused operation, or restarts an interrupted or failed one. */
    fun resume(operation: Operation) {
        if (operation.job != 0L) {
            operation.status = Status.RUNNING
            Native.jobPause(operation.job, false)
        } else {
            operation.status = Status.QUEUED
            operation.error = null
        }
        start()
    }

    /** Stops for good. Originals are never removed; finished copies are kept. */
    fun cancel(operation: Operation) {
        if (operation.job != 0L) {
            operation.cancelRequested = true
            Native.jobCancel(operation.job)
        } else {
            discard(operation)
        }
    }

    /** The system is stopping background work: keep everything resumable. */
    fun interruptAll() {
        operations.filter { it.active }.forEach {
            if (it.job != 0L) {
                Native.jobStop(it.job)
            } else {
                it.status = Status.INTERRUPTED
            }
        }
    }

    /** Called only after Android has successfully promoted the service to foreground. */
    fun serviceStarted() {
        serviceStarting = false
        serviceActive = true
    }

    /** Start queued work after the service has handled its start command. */
    fun serviceReady() {
        if (serviceActive) launchWorker()
    }

    /** Android rejected foreground-service startup; never silently run unprotected work. */
    fun serviceStartFailed() {
        serviceStarting = false
        serviceActive = false
        operations.filter { it.active }.forEach {
            it.error = "Android did not allow the background service to start. Resume this operation when Refrakt can run it."
            if (it.job != 0L) {
                Native.jobStop(it.job)
            } else {
                it.status = Status.INTERRUPTED
            }
        }
        completion = Completion(
            "Background service could not start. Your operation was saved; open File operations and resume it later.",
            false,
        )
    }

    /**
     * The service is about to stop itself. Anything queued from now on must start
     * it again, and must not be interrupted when the old one is destroyed.
     */
    fun serviceStopping() {
        serviceActive = false
    }

    /** A service that disappears unexpectedly must not leave the queue running unprotected. */
    fun serviceStopped() {
        // Already handled if it said it was stopping, or never started.
        if (!serviceActive) return
        serviceActive = false
        serviceStarting = false
        if (operations.any { it.active }) interruptAll()
    }

    /**
     * The spec goes first, and surely: a spec that came back without its
     * journal would offer to run a finished operation again from the start.
     */
    private fun forget(id: String) {
        specFile(id).delete()
        runCatching { Durable.syncFolder(folder) }
        recordFile(id).delete()
    }

    private fun discard(operation: Operation) {
        operations.remove(operation)
        val id = operation.spec.id
        scope.launch(Dispatchers.IO) {
            val record = recordFile(id)
            // If the drive is missing, there is nothing we can clean up.
            if (record.exists()) runCatching { Native.discardJournal(record.path, id) }
            forget(id)
        }
    }

    private fun start() {
        val app = context ?: return
        if (serviceActive) {
            launchWorker()
            return
        }
        if (serviceStarting) return

        serviceStarting = true
        try {
            app.startForegroundService(Intent(app, OperationService::class.java))
        } catch (e: RuntimeException) {
            // Includes Android's background-start restriction and missing FGS permission/type failures.
            serviceStartFailed()
        }
    }

    private fun launchWorker() {
        if (!serviceActive || worker?.isActive == true) return
        worker = scope.launch {
            while (serviceActive) {
                val next = operations.firstOrNull { it.status == Status.QUEUED } ?: break
                run(next)
            }
        }
    }

    private suspend fun run(operation: Operation) {
        val job = Native.jobNew()
        operation.job = job
        operation.cancelRequested = false
        operation.status = Status.RUNNING
        // An extract that has run before keeps its files when cancelled.
        val resumed = recordFile(operation.spec.id).length() > 0
        val poller = scope.launch {
            while (true) {
                delay(300)
                val (done, total, items) = Native.jobProgress(job)
                operation.done = done
                operation.total = total
                operation.items = items
            }
        }
        try {
            val message = withContext(Dispatchers.IO) { execute(operation.spec, job) }
            operations.remove(operation)
            forget(operation.spec.id)
            completion = Completion(message, true)
        } catch (e: CancellationException) {
            if (operation.cancelRequested) {
                discard(operation)
                val message = when {
                    operation.spec.type == OperationType.DELETE ->
                        "Delete cancelled. Items already deleted cannot be restored; remaining items were left in place."
                    operation.spec.type == OperationType.EXTRACT && !resumed ->
                        "Extract cancelled. The partly extracted files were removed."
                    else -> "${operation.spec.title} cancelled. Finished items were kept."
                }
                completion = Completion(message, true)
            } else {
                operation.status = Status.INTERRUPTED
            }
        } catch (e: Exception) {
            operation.status = Status.FAILED
            operation.error = e.message ?: "Operation failed"
            completion = Completion("${operation.spec.title} failed: ${operation.error}", false)
        } finally {
            poller.cancel()
            operation.job = 0L
            Native.jobFree(job)
        }
    }

    /** Replaced files go to the trash of the volume they are on. */
    private fun sync(spec: OperationSpec, job: Long, record: String): String {
        val app = requireNotNull(context)
        val volume = requireNotNull(
            Storage.roots(app).map { it.location }
                .filter { spec.dest == it || spec.dest.startsWith("$it/") }
                .maxByOrNull { it.length },
        ) { "The destination storage is not available" }
        val days = app.getSharedPreferences("facet", Context.MODE_PRIVATE).getInt("trashDays", 30)
        val skipped = Native.sync(
            spec.sources.drop(1).toTypedArray(), spec.sources.first(), spec.dest, volume,
            System.currentTimeMillis(), days * 86_400_000L, job, record, spec.id,
        )
        return "Sync finished" +
            if (skipped > 0) ", $skipped left alone because they changed or could not be moved to Trash" else ""
    }

    private fun execute(spec: OperationSpec, job: Long): String {
        val record = recordFile(spec.id).path
        val sources = spec.sources.toTypedArray()
        return when (spec.type) {
            OperationType.COPY, OperationType.MOVE -> {
                val moving = spec.type == OperationType.MOVE
                val skipped = Native.transfer(sources, spec.dest, moving, spec.conflict, job, record, spec.id)
                "${spec.title} finished" + if (skipped > 0) ", $skipped skipped" else ""
            }
            OperationType.DELETE -> {
                Native.delete(sources, job)
                "Deleted"
            }
            OperationType.COMPRESS -> "Created ${File(Native.compress(sources, spec.dest, job, record, spec.id)).name}"
            OperationType.EXTRACT ->
                "Extracted to ${File(Native.extract(sources.single(), spec.dest, job, record, spec.id)).name}"
            OperationType.SYNC -> sync(spec, job, record)
        }
    }
}
