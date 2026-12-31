package com.ninelivesaudio.app.service.download

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.ninelivesaudio.app.service.DownloadManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Handles the download notification's action buttons. Pause/Resume act on the
 * whole queue; Cancel drops the book the notification names and lets the queue
 * continue.
 *
 * Plain BroadcastReceiver; it resolves its dependencies through a Hilt
 * [EntryPoint] and does its work on a goAsync() coroutine.
 */
class DownloadActionReceiver : BroadcastReceiver() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Deps {
        fun downloadManager(): DownloadManager
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, Deps::class.java)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (action) {
                    DownloadNotifications.ACTION_PAUSE -> deps.downloadManager().pauseQueue()
                    DownloadNotifications.ACTION_RESUME -> deps.downloadManager().resumeQueue()
                    DownloadNotifications.ACTION_CANCEL ->
                        deps.downloadManager().cancelFromNotification(DownloadNotifications.cancelTargetId(intent))
                }
            } finally {
                pending.finish()
            }
        }
    }
}
