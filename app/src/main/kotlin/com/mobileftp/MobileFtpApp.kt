package com.mobileftp

import android.app.Application
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import com.mobileftp.worker.TemporaryWorkspaceRetentionWorker
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import java.util.concurrent.TimeUnit

@HiltAndroidApp
class MobileFtpApp : Application(), Configuration.Provider {

    @Inject lateinit var workConfiguration: Configuration

    override val workManagerConfiguration: Configuration
        get() = workConfiguration

    override fun onCreate() {
        super.onCreate()
        // Initialize WorkManager early so the Hilt-configured factory takes effect.
        WorkManager.initialize(this, workConfiguration)
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            RETENTION_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<TemporaryWorkspaceRetentionWorker>(1, TimeUnit.DAYS).build()
        )
    }

    private companion object {
        const val RETENTION_WORK_NAME = "temporary-workspace-retention"
    }
}
