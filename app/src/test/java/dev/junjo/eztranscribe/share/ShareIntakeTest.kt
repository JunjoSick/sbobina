package dev.junjo.eztranscribe.share

import android.content.Intent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareIntakeTest {

    @Test
    fun `detects intents replayed from Recents history`() {
        assertTrue(ShareIntake.isLaunchedFromHistory(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        assertTrue(
            ShareIntake.isLaunchedFromHistory(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY,
            ),
        )
    }

    @Test
    fun `fresh share intent flags are not treated as history launches`() {
        assertFalse(ShareIntake.isLaunchedFromHistory(0))
        assertFalse(
            ShareIntake.isLaunchedFromHistory(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_NEW_DOCUMENT or
                    Intent.FLAG_ACTIVITY_MULTIPLE_TASK,
            ),
        )
    }
}
