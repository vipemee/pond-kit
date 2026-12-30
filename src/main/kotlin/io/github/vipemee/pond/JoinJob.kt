package io.github.vipemee.pond

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/** [Pond.check] with the app closed (platform scheduler: no push service, no Google). One check each time, then the next is set. */
class JoinJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val pond = try {
            applicationContext.pond
        } catch (e: Exception) {
            PondLog.log("groups", "no check: ${e.javaClass.simpleName}")
            return false
        }
        pond.check {
            jobFinished(params, false)
            pond.expect(again = true)
        }
        return true
    }

    override fun onStopJob(params: JobParameters) = false

    companion object {
        /** Among the jobs of the app: not one an app would pick. */
        const val ID = 0x706F6E64

        /** One already set for sooner is kept, unless it is the one that just ran ([again]). */
        internal fun schedule(context: Context, delayMs: Long, again: Boolean) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (!again && scheduler.getPendingJob(ID)?.let { it.minLatencyMillis <= delayMs } == true) return
            scheduler.schedule(
                JobInfo.Builder(ID, ComponentName(context, JoinJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setMinimumLatency(delayMs).build(),
            )
        }

        internal fun cancel(context: Context) = context.getSystemService(JobScheduler::class.java).cancel(ID)
    }
}
