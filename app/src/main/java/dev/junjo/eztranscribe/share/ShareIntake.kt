package dev.junjo.eztranscribe.share

import android.content.Intent
import android.net.Uri

/** Pulls the shared audio out of the intents declared in the manifest. */
object ShareIntake {

    fun urisFrom(intent: Intent?): List<Uri> {
        // Reopening the task from Recents replays the launch intent with this flag; if the app
        // originally started from a WhatsApp share, that URI's temporary read grant is long gone.
        if (intent == null || isLaunchedFromHistory(intent.flags)) return emptyList()
        return when (intent.action) {
            Intent.ACTION_SEND ->
                listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))

            Intent.ACTION_SEND_MULTIPLE ->
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()

            else -> emptyList()
        }
    }

    internal fun isLaunchedFromHistory(flags: Int): Boolean =
        flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
}
