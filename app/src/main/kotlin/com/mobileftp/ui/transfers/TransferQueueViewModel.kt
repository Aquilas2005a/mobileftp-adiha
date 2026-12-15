package com.mobileftp.ui.transfers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkManager
import com.mobileftp.data.repository.TransferRepository
import com.mobileftp.domain.model.TransferChunk
import com.mobileftp.domain.model.TransferJob
import com.mobileftp.domain.model.TransferState
import com.mobileftp.domain.usecase.ResumeTransferUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.max

data class TransferQueueState(
    val active: List<TransferJob> = emptyList(),
    val pending: List<TransferJob> = emptyList(),
    val completed: List<TransferJob> = emptyList(),
    val totalSpeedBps: Long = 0L
)

@HiltViewModel
class TransferQueueViewModel @Inject constructor(
    private val repository: TransferRepository,
    private val workManager: WorkManager,
    private val resumeUseCase: ResumeTransferUseCase
) : ViewModel() {

    private val speedSamples = mutableMapOf<Long, Pair<Long, Long>>()

    val state: StateFlow<TransferQueueState> = repository.observeJobs().map { jobs ->
        val now = System.currentTimeMillis()
        val activeJobs = jobs.filter { it.state == TransferState.ACTIVE }
        val speed = activeJobs.sumOf { job ->
            val previous = speedSamples.put(job.id, job.transferredBytes to now)
            if (previous == null) 0L else
                (job.transferredBytes - previous.first).coerceAtLeast(0L) * 1000L /
                    max(1L, now - previous.second)
        }
        speedSamples.keys.retainAll(activeJobs.map { it.id }.toSet())
        TransferQueueState(
            active = jobs.filter { it.state == TransferState.ACTIVE },
            pending = jobs.filter { it.state == TransferState.QUEUED || it.state == TransferState.PAUSED },
            completed = jobs.filter { it.state in setOf(TransferState.COMPLETED, TransferState.FAILED, TransferState.CANCELLED) },
            totalSpeedBps = speed
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), TransferQueueState())

    fun observeChunks(jobId: Long): kotlinx.coroutines.flow.Flow<List<TransferChunk>> =
        repository.observeChunks(jobId)

    fun cancel(jobId: Long) {
        viewModelScope.launch {
            workManager.cancelUniqueWork("ftp-transfer-$jobId")
            repository.setJobState(jobId, TransferState.CANCELLED)
        }
    }

    fun retry(jobId: Long) {
        viewModelScope.launch { resumeUseCase(jobId) }
    }

    fun delete(jobId: Long) {
        viewModelScope.launch {
            workManager.cancelUniqueWork("ftp-transfer-$jobId")
            repository.deleteJob(jobId)
        }
    }

    fun reorder(jobId: Long, newPriority: Int) {
        viewModelScope.launch { repository.setPriority(jobId, newPriority) }
    }

    fun clearFinished() {
        viewModelScope.launch { repository.clearFinished() }
    }
}
