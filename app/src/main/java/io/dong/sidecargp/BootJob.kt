package io.dong.sidecargp

import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Intent

/**
 * 持久化任务：开机后由系统 JobScheduler 拉起本进程再启动代理服务。
 * 华为的「自启动管理」会拦截 BOOT_COMPLETED，但系统发起的持久化任务通常不拦。
 */
class BootJob : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        try {
            startForegroundService(Intent(this, ProxyService::class.java))
        } catch (_: Throwable) {
        }
        jobFinished(params, false)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
