package dev.facet.files.core

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream

/** Changes that survive power loss. See durable.rs, which does the same for the engine. */
object Durable {
    /** Replaces [target] with [bytes] through [staging], beside it. Old or new, never half. */
    fun replace(target: File, staging: File, bytes: ByteArray) {
        FileOutputStream(staging).use {
            it.write(bytes)
            it.fd.sync()
        }
        check(staging.renameTo(target)) { "Could not replace the file" }
        target.parentFile?.let(::syncFolder)
    }

    /** Volumes that cannot sync a folder are let through. */
    fun syncFolder(folder: File) {
        try {
            val descriptor = Os.open(folder.path, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(descriptor)
            } finally {
                Os.close(descriptor)
            }
        } catch (e: ErrnoException) {
            val unsupported = e.errno == OsConstants.EINVAL || e.errno == OsConstants.ENOSYS ||
                e.errno == OsConstants.EOPNOTSUPP || e.errno == OsConstants.EACCES || e.errno == OsConstants.EPERM
            if (!unsupported) throw e
        }
    }
}
