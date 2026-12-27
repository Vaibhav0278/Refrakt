package dev.facet.files.core

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runs a blocking engine call on the IO dispatcher with a native job. Cancelling
 * the coroutine cancels the job, which makes the native call return early.
 */
suspend fun <T> withJob(onStart: (Long) -> Unit = {}, block: (Long) -> T): T {
    val id = Native.jobNew()
    try {
        onStart(id)
        return coroutineScope {
            val canceller = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    Native.jobCancel(id)
                }
            }
            try {
                withContext(Dispatchers.IO) { block(id) }
            } finally {
                canceller.cancel()
            }
        }
    } finally {
        Native.jobFree(id)
    }
}
