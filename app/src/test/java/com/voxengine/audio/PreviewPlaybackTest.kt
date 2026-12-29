package com.voxengine.audio

import android.media.AudioTrack
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class PreviewPlaybackTest {
    @Test fun playbackFinishesEvenWhenStaticTrackKeepsReportingPlaying() = runTest {
        var head = 0
        awaitPreviewEnd(1200, { head += 400; head }) { AudioTrack.PLAYSTATE_PLAYING }
        assertEquals(1200, head)
    }

    @Test fun pauseDoesNotReleaseOrTimeOutAndResumeReachesEnd() = runTest {
        var paused = true
        var head = 0
        val playback = launch {
            awaitPreviewEnd(4, { head }) {
                if (paused) AudioTrack.PLAYSTATE_PAUSED else {
                    head++
                    AudioTrack.PLAYSTATE_PLAYING
                }
            }
        }
        delay(7000)
        assertTrue(playback.isActive)
        paused = false
        playback.join()
        assertEquals(4, head)
    }

    @Test fun cancellationAndStalledAudioBothExitTheWait() = runTest {
        val playback = launch { awaitPreviewEnd(100, { 0 }) { AudioTrack.PLAYSTATE_PLAYING } }
        delay(100)
        playback.cancelAndJoin()
        assertTrue(playback.isCancelled)
        val failure = runCatching {
            awaitPreviewEnd(100, { 0 }) { AudioTrack.PLAYSTATE_PLAYING }
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
    }
}
