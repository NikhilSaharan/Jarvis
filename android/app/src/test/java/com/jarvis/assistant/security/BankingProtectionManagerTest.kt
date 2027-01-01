package com.jarvis.assistant.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BankingProtectionManagerTest {

    @Test
    fun isBankingApp_recognizesKnownUpiAndBankPackages() {
        assertTrue(BankingProtectionManager.isBankingApp("com.phonepe.app"))
        assertTrue(BankingProtectionManager.isBankingApp("  COM.GOOGLE.ANDROID.APPS.NBU.PAISA.USER "))
        assertTrue(BankingProtectionManager.isBankingApp("net.one97.paytm"))
    }

    @Test
    fun isBankingApp_rejectsRegularAppsAndBlankInput() {
        assertFalse(BankingProtectionManager.isBankingApp("com.instagram.android"))
        assertFalse(BankingProtectionManager.isBankingApp(""))
        assertFalse(BankingProtectionManager.isBankingApp(null))
    }
}
