package com.jetzhu.aac.sync

import org.junit.Assert.assertEquals
import org.junit.Test

/** 同步用不用移动数据的那张表(SyncPolicy)。 */
class SyncPolicyTest {
    @Test
    fun wifi_sendsEverything() {
        assertEquals(SyncAllowance(text = true, audio = true), SyncPolicy.allowance(NetKind.UNMETERED, textOnMobile = false))
    }

    @Test
    fun mobileData_textOnlyWhenTheUserAllowsIt_audioNever() {
        assertEquals(SyncAllowance(text = false, audio = false), SyncPolicy.allowance(NetKind.METERED, textOnMobile = false))
        assertEquals(SyncAllowance(text = true, audio = false), SyncPolicy.allowance(NetKind.METERED, textOnMobile = true))
    }

    @Test
    fun noNetwork_nothing() {
        assertEquals(SyncAllowance(text = false, audio = false), SyncPolicy.allowance(NetKind.NONE, textOnMobile = true))
    }
}
