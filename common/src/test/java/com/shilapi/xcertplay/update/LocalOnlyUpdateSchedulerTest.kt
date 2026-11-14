package com.shilapi.xcertplay.update

import androidx.work.impl.WorkManagerImpl
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** HaloPlay must retire legacy scheduled work without replacing it with another network job. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class LocalOnlyUpdateSchedulerTest {
    @Test fun repeatedLaunchesOnlyCancelBothLegacyUpdateJobs() {
        val context = RuntimeEnvironment.getApplication()
        val manager = mock(WorkManagerImpl::class.java)
        // WorkManager's Kotlin companion and its Java facade share this supported test delegate.
        // Using the delegate covers either call path without starting a database or worker threads.
        WorkManagerImpl.setDelegate(manager)
        try {
            repeat(2) { BackgroundUpdateScheduler.schedule(context) }
            verify(manager, times(2)).cancelUniqueWork("diplay-periodic-update-check")
            verify(manager, times(2)).cancelUniqueWork("diplay-open-update-check")
            verifyNoMoreInteractions(manager)
        } finally {
            WorkManagerImpl.setDelegate(null)
        }
    }
}
