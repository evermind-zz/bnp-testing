package org.schabi.newpipe.brave

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.preference.PreferenceManager
import org.schabi.newpipe.R
import org.schabi.newpipe.error.ErrorInfo
import org.schabi.newpipe.error.UserAction
import org.schabi.newpipe.extractor.ServiceList

/**
 * User-facing SABR helpers: one-time implication hints when enabling SABR in settings and
 * a throttled hint when YouTube stream/play/download errors happen while SABR is disabled.
 */
object SabrUi {
    private const val HINT_THROTTLE_MS = 60_000L

    private var lastHintAt = 0L

    @JvmStatic
    @Synchronized
    fun maybeShowEnableHint(context: Context, errorInfo: ErrorInfo) {
        if (errorInfo.serviceId != ServiceList.YouTube.serviceId) {
            return
        }
        if (!isStreamAction(errorInfo.userAction)) {
            return
        }
        val appContext = context.applicationContext
        val prefs = PreferenceManager.getDefaultSharedPreferences(appContext)
        if (prefs.getBoolean(appContext.getString(R.string.sabr_enabled_key), false)) {
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (lastHintAt != 0L && now - lastHintAt < HINT_THROTTLE_MS) {
            return
        }
        lastHintAt = now
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(appContext, R.string.sabr_enable_hint_toast, Toast.LENGTH_LONG).show()
        }
    }

    private fun isStreamAction(action: UserAction): Boolean {
        return when (action) {
            UserAction.REQUESTED_STREAM,
            UserAction.PLAY_STREAM,
            UserAction.PLAY_ON_POPUP,
            UserAction.DOWNLOAD_OPEN_DIALOG,
            UserAction.DOWNLOAD_FAILED,
            UserAction.DOWNLOAD_POSTPROCESSING -> true
            else -> false
        }
    }
}
