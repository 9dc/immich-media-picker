package io.github.immichmediapicker.work

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.app.job.JobWorkItem
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.OperationCanceledException
import android.os.SystemClock
import io.github.immichmediapicker.data.ImmichRepository
import io.github.immichmediapicker.local.MediaIndexRetryException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Purpose: coalesce provider background work while exposing its lifetime to Android.
 * Invocation: provider callbacks request sync; LocalMediaIndex requests a warmup.
 * Contract: stable JobInfo plus enqueue preserves new requests racing completion. Requests coalesce
 * within a process; recreation may add a redundant item, which is safe for cached/rate-limited work.
 * Verification: request work during completion and confirm it is not lost or used to stop a run.
 */
internal object ProviderWork {
    const val INDEX_JOB = 0x494D01
    const val SYNC_JOB = 0x494D02
    private val index = Request()
    private val sync = Request()
    // Match the existing remote-query backoff and avoid hammering a detached volume.
    private const val RETRY_DELAY_MS = 30_000L

    fun isIndexPending(): Boolean = index.pending.get()

    fun requestIndex(context: Context) = request(context, INDEX_JOB)

    fun requestSync(context: Context) = request(context, SYNC_JOB)

    fun started(jobId: Int) {
        state(jobId).pending.set(true)
    }

    fun finished(jobId: Int) {
        state(jobId).pending.set(false)
    }

    private fun state(jobId: Int): Request = when (jobId) {
        INDEX_JOB -> index
        SYNC_JOB -> sync
        else -> error("Unknown provider job $jobId")
    }

    /**
     * Purpose: enqueue at most one outstanding request per work type in this process.
     * Invocation: provider sync callbacks and local-index warmup requests.
     * Contract: enqueue never cancels a running job; rejected submissions reopen after backoff.
     * Verification: submit during completion and under scheduler rejection before device acceptance.
     */
    private fun request(context: Context, jobId: Int) {
        val request = state(jobId)
        if (SystemClock.uptimeMillis() < request.retryAfter.get() ||
            !request.pending.compareAndSet(false, true)
        ) return
        var accepted = false
        try {
            val scheduler = requireNotNull(context.getSystemService(JobScheduler::class.java))
            accepted = scheduler.enqueue(
                JobInfo.Builder(jobId, ComponentName(context, ProviderWorkService::class.java))
                    .setBackoffCriteria(RETRY_DELAY_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                    .build(),
                JobWorkItem(Intent()),
            ) == JobScheduler.RESULT_SUCCESS
        } finally {
            if (!accepted) {
                request.retryAfter.set(SystemClock.uptimeMillis() + RETRY_DELAY_MS)
                request.pending.set(false)
            }
        }
    }

    private class Request {
        val pending = AtomicBoolean(false)
        val retryAfter = AtomicLong(0L)
    }
}

/**
 * Purpose: keep indexing and change polling out of the cached-process lifecycle.
 * Invocation: JobScheduler starts either of the two coalesced provider jobs.
 * Contract: IO runs off-main; onStopJob cancels real queries/calls. Run identity gates every
 * completion so a stopped run cannot finish a newer run. Empty-queue completion is owned by
 * dequeueWork, not jobFinished(false); expected volume failures request a backed-off retry.
 * Verification: exercise stop/restart, unavailable storage, and a slow sync before device acceptance.
 */
class ProviderWorkService : JobService() {
    private val executor = Executors.newFixedThreadPool(2)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = mutableMapOf<Int, RunningWork>()

    /**
     * Purpose: drain work under a job lifetime without racing the next enqueue.
     * Invocation: Android's onStartJob callback for an index or sync job.
     * Contract: complete each item, then dequeue again so Android atomically decides when to stop.
     * Verification: enqueue during the last item's completion; the new item must still execute.
     */
    override fun onStartJob(params: JobParameters): Boolean {
        if (params.jobId != ProviderWork.INDEX_JOB && params.jobId != ProviderWork.SYNC_JOB) return false
        val work = RunningWork()
        running[params.jobId] = work
        executor.execute {
            var retry = false
            try {
                work.signal.throwIfCanceled()
                while (true) {
                    work.signal.throwIfCanceled()
                    val item = params.dequeueWork() ?: break
                    ProviderWork.started(params.jobId)
                    val repository = ImmichRepository.get(applicationContext)
                    if (repository.isConfigured) {
                        if (params.jobId == ProviderWork.INDEX_JOB) {
                            repository.rebuildLocalMediaIndex(work.signal)
                        } else if (repository.pollChanges(cancellationSignal = work.signal)) {
                            work.signal.throwIfCanceled()
                            repository.notifyPickerOfChanges()
                        }
                    }
                    work.signal.throwIfCanceled()
                    // Release the local coalescer before completing the item. A request arriving
                    // now is enqueued into this run or a new one, never dropped behind a finish.
                    ProviderWork.finished(params.jobId)
                    try {
                        params.completeWork(item)
                    } catch (error: IllegalArgumentException) {
                        // Android may have stopped this run just after the cancellation check.
                        if (!work.signal.isCanceled) throw error
                        break
                    }
                }
            } catch (_: MediaIndexRetryException) {
                retry = true
            } catch (error: OperationCanceledException) {
                if (!work.signal.isCanceled) throw error
            } finally {
                mainHandler.post {
                    if (running[params.jobId] === work) {
                        running.remove(params.jobId)
                        if (retry) jobFinished(params, true)
                    }
                }
            }
        }
        return true
    }

    /**
     * Purpose: stop actual IO when Android ends the job's execution window.
     * Invocation: JobScheduler's stop callback, including quota or constraint changes.
     * Contract: remove this run before cancelling; its unfinished items are retried by Android.
     * Verification: stop a blocked query and a slow HTTP call; neither may finish a replacement run.
     */
    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.signal?.cancel()
        return true
    }

    /**
     * Purpose: release the service's workers after its jobs end.
     * Invocation: Android destroys the JobService.
     * Contract: cancel all remaining IO before discarding run identities and executor tasks.
     * Verification: destroy after stop/restart and check for surviving background requests.
     */
    override fun onDestroy() {
        running.values.forEach { it.signal.cancel() }
        running.clear()
        executor.shutdownNow()
        super.onDestroy()
    }

    private class RunningWork {
        val signal = CancellationSignal()
    }
}
