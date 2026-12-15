// Copyright 2026, AsteriskMETA contributors
// SPDX-License-Identifier: GPL-3.0

package features.updater

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateNotificationTest {
    @Test
    fun notifiesOnceForTheSameVersionAndAgainForANewerOne() {
        assertTrue(shouldNotify(684, 0))
        assertFalse(shouldNotify(684, 684))
        assertTrue(shouldNotify(685, 684))
    }

    @Test
    fun manualCheckAlwaysReportsItsResult() {
        assertTrue(shouldNotify(684, 684, force = true))
    }
}
