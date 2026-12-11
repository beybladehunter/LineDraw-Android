package com.linedraw.app.usage

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UsageConsentTest {
    private lateinit var prefs: SharedPreferences
    @Before fun setup() {
        prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("usage-test", 0)
        prefs.edit().clear().commit()
    }
    @Test fun explicitAgreementPersistsAcrossReopenAndDeclineClearsIt() {
        val consent = UsageConsent(prefs)
        assertFalse(consent.accepted.value)
        assertTrue(consent.accept()); assertTrue(UsageConsent(prefs).accepted.value)
        consent.decline()
        assertFalse(consent.accepted.value); assertFalse(UsageConsent(prefs).accepted.value)
    }
    @Test fun changedDeclarationRequiresNewConsent() {
        val old = UsageConsent(prefs, UsageDeclaration.VERSION - 1); old.accept()
        val revised = UsageConsent(prefs, UsageDeclaration.VERSION)
        assertFalse(revised.accepted.value)
        assertTrue(revised.accept()); assertTrue(UsageConsent(prefs, UsageDeclaration.VERSION).accepted.value)
    }
    @Test fun failedPersistenceDoesNotGrantAccess() {
        val failed = object : SharedPreferences by prefs {
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor by prefs.edit() {
                override fun putInt(key: String?, value: Int): SharedPreferences.Editor = this
                override fun commit() = false
            }
        }
        val consent = UsageConsent(failed)
        assertFalse(consent.accept()); assertFalse(consent.accepted.value)
    }
    @Test fun oldAccessibilityEraConsentVersionIsNotReused() {
        // 0.1.x 的聲明（版本 4）是無障礙模式；API 模式必須重新取得同意。
        UsageConsent(prefs, 4).accept()
        assertFalse(UsageConsent(prefs).accepted.value)
        assertEquals(5, UsageDeclaration.VERSION)
    }
}
