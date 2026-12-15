package com.mobileftp.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.mobileftp.util.StorageUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/** Purges only temporary workspace files that have not changed for 30 days. */
class TemporaryWorkspaceRetentionWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        runCatching {
            val workspace = StorageUtils.temporaryWorkspace(applicationContext)
            val cutoff = System.currentTimeMillis() - RETENTION_MS
            purgeExpired(workspace, cutoff)
        }.fold({ Result.success() }, { Result.retry() })
    }

    private fun purgeExpired(directory: File, cutoff: Long) {
        directory.listFiles()?.forEach { entry ->
            if (entry.isDirectory) {
                purgeExpired(entry, cutoff)
                if (entry.listFiles().isNullOrEmpty() && entry.lastModified() < cutoff) {
                    entry.delete()
                }
            } else if (entry.lastModified() < cutoff) {
                entry.delete()
            }
        }
    }

    private companion object {
        val RETENTION_MS: Long = TimeUnit.DAYS.toMillis(30)
    }
}
