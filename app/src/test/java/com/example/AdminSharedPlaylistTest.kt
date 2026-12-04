package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.auth.AuthManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AdminSharedPlaylistTest {

    @Test
    fun adminEmailCheckMatchesOwnerAccountCaseInsensitively() {
        assertTrue(AuthManager.isAdminEmail("meta58583200@gmail.com"))
        assertTrue(AuthManager.isAdminEmail("  META58583200@GMAIL.COM "))
        assertFalse(AuthManager.isAdminEmail("listener@example.com"))
        assertFalse(AuthManager.isAdminEmail(null))
    }

    @Test
    fun isCurrentUserAdminRespectsUnlockedFlag() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("spring_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        assertFalse(AuthManager.isCurrentUserAdmin(context))

        prefs.edit().putBoolean("developer_mode_unlocked", true).commit()
        assertTrue(AuthManager.isCurrentUserAdmin(context))
    }
}
