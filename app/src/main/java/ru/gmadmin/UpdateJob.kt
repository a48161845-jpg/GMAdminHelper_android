package ru.gmadmin

import android.app.job.JobParameters
import android.app.job.JobService

class UpdateJob : JobService() {
    override fun onStartJob(p: JobParameters): Boolean {
        Updates.notifyIfNew(this) { jobFinished(p, false) }
        return true
    }
    override fun onStopJob(p: JobParameters): Boolean = false
}
