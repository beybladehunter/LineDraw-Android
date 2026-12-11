package com.linedraw.app.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator

class AccountStorageTest {
    @get:Rule val tmp = TemporaryFolder()

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val box = AesGcmBox { key }
    private val sync = ClockSync(SystemClockImpl)
    private fun manager(store: AccountStore, max: Int?) =
        AccountManager(store, AccountPolicy(max, "開源版只支援 1 個 LINE 帳號"), sync, { Settings() })
    private fun token(sub: String, name: String = "N") = tokenOf(sub, System.currentTimeMillis() + 3_600_000, name)

    // ── 帳號數上限（開源版 1、其他不限）──
    @Test fun openSourceEditionAllowsOnlyOneAccountWithExplicitMessage() {
        val m = manager(MemoryAccountStore(), 1)
        assertEquals(AddCheck.Allowed, m.checkCanAdd())
        assertTrue(m.completeLogin(LoginTarget.New("a1", "p1"), token("U1")) is LoginOutcome.Added)
        val blocked = m.checkCanAdd()
        assertTrue(blocked is AddCheck.Blocked); assertEquals("開源版只支援 1 個 LINE 帳號", (blocked as AddCheck.Blocked).message)
        val second = m.completeLogin(LoginTarget.New("a2", "p2"), token("U2"))
        assertTrue(second is LoginOutcome.LimitReached); assertEquals(1, m.accounts.value.size)
    }

    @Test fun limitDoesNotBlockReloginOrSameLineAccountAddedAgain() {
        val m = manager(MemoryAccountStore(), 1)
        m.completeLogin(LoginTarget.New("a1", "p1"), token("U1"))
        assertTrue(m.completeLogin(LoginTarget.Relogin("a1"), token("U1")) is LoginOutcome.Updated)
        val again = m.completeLogin(LoginTarget.New("a2", "p2"), token("U1"))
        assertTrue("同一個 LINE 帳號再加入＝更新原帳號", again is LoginOutcome.Updated && (again as LoginOutcome.Updated).duplicateOfNew)
        assertEquals(1, m.accounts.value.size)
    }

    @Test fun otherEditionsHaveNoLimit() {
        val m = manager(MemoryAccountStore(), null)
        repeat(12) { assertTrue(m.completeLogin(LoginTarget.New("a$it", "p$it"), token("U$it")) is LoginOutcome.Added) }
        assertEquals(12, m.accounts.value.size); assertEquals(AddCheck.Allowed, m.checkCanAdd())
    }

    @Test fun reloginWithDifferentSubIsRejected() {
        val m = manager(MemoryAccountStore(), 1)
        m.completeLogin(LoginTarget.New("a1", "p1"), token("U1"))
        val before = m.get("a1")!!.idToken
        val out = m.completeLogin(LoginTarget.Relogin("a1"), token("U2"))
        assertTrue(out is LoginOutcome.WrongAccount); assertEquals(before, m.get("a1")!!.idToken)
    }

    // ── 加密儲存 ──
    @Test fun tokenIsEncryptedOnDiskAndRoundTrips() {
        val file = File(tmp.root, "accounts.json")
        val tk = token("Usub1", "小明")
        manager(FileAccountStore(file, box), 1).completeLogin(LoginTarget.New("a1", "profile-a1"), tk)
        val raw = file.readText()
        assertFalse("檔案內不得出現 id_token 明文", raw.contains(tk.idToken))
        assertFalse(raw.contains(tk.idToken.substringAfter('.').substringBefore('.')))
        assertTrue(raw.contains("idTokenEnc"))
        val loaded = FileAccountStore(file, box).load().single()
        assertEquals(tk.idToken, loaded.idToken); assertEquals("Usub1", loaded.sub); assertEquals("小明", loaded.displayName)
        assertEquals("profile-a1", loaded.profile); assertEquals(tk.claims.expiresAtMs, loaded.expiresAtMs)
    }

    @Test fun wrongKeyOrTamperedCiphertextYieldsNeedsLoginNotCrash() {
        val file = File(tmp.root, "accounts.json")
        manager(FileAccountStore(file, box), 1).completeLogin(LoginTarget.New("a1", "p"), token("U1"))
        val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val a = FileAccountStore(file, AesGcmBox { otherKey }).load().single()
        assertNull(a.idToken); assertNull(a.expiresAtMs)
        assertEquals(AccountStatus.needs_login, manager(MemoryAccountStore(), 1).status(a))
    }

    @Test fun aesGcmBoxRoundTripAndAuthentication() {
        val c = box.encrypt("secret-token-ααα")
        assertEquals("secret-token-ααα", box.decrypt(c))
        assertNotEquals("每次加密 IV 不同", c, box.encrypt("secret-token-ααα"))
        val raw = java.util.Base64.getDecoder().decode(c); raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 1).toByte()
        assertTrue(runCatching { box.decrypt(java.util.Base64.getEncoder().encodeToString(raw)) }.isFailure)
    }

    @Test fun accountToStringNeverPrintsToken() {
        val m = manager(MemoryAccountStore(), 1)
        val tk = token("U1"); m.completeLogin(LoginTarget.New("a1", "p"), tk)
        assertFalse(m.get("a1")!!.toString().contains(tk.idToken))
    }

    @Test fun recordKeyIsHashedAndStable() {
        val a = Account.recordKeyOf("Uabc")
        assertTrue(a.startsWith("acct:")); assertEquals(5 + 16, a.length); assertFalse(a.contains("Uabc"))
        assertEquals(a, Account.recordKeyOf("Uabc")); assertNotEquals(a, Account.recordKeyOf("Uabd"))
    }

    // ── 設定與任務持久化 ──
    @Test fun settingsDefaultsMatchSpecAndPersist() {
        val d = Settings()
        assertTrue(d.retryEnabled); assertEquals(3, d.retryIntervalSec); assertEquals(30, d.retryMaxAttempts)
        assertEquals(10, d.expiryWarnMin); assertEquals(15, d.reloginLeadMin); assertTrue(d.notificationsEnabled)
        val store = FileSettingsStore(File(tmp.root, "s.json"))
        assertEquals(d, store.load())
        store.save(Settings(retryEnabled = false, retryIntervalSec = 9, retryMaxAttempts = 77, expiryWarnMin = 20, reloginLeadMin = 30, notificationsEnabled = false))
        val back = FileSettingsStore(File(tmp.root, "s.json")).load()
        assertEquals(Settings(false, 9, 77, 20, 30, false), back)
    }

    @Test fun settingsAreClampedToSpecRanges() {
        val s = Settings(retryIntervalSec = 0, retryMaxAttempts = 5000, expiryWarnMin = 99, reloginLeadMin = -3).sanitized()
        assertEquals(1, s.retryIntervalSec); assertEquals(999, s.retryMaxAttempts); assertEquals(50, s.expiryWarnMin); assertEquals(1, s.reloginLeadMin)
        assertEquals(120, Settings(retryIntervalSec = 500).sanitized().retryIntervalSec)
        assertEquals(55, Settings(reloginLeadMin = 70).sanitized().reloginLeadMin)
        assertEquals(1, Settings(retryMaxAttempts = 0).sanitized().retryMaxAttempts)
    }

    @Test fun jobsPersistWithEveryField() {
        val store = FileJobStore(File(tmp.root, "jobs.json"))
        val j = Job("id1", KEY1, "coupon:app:$KEY1", "標題", "acct", JobMode.at_start, 1_000L, 900L, 5_000L, JobState.retry_wait,
            attempt = 3, maxAttempts = 30, nextRetryAtMs = 2_000L, result = "WON", message = "訊息", reloginNoticeSent = true,
            expiringNoticeSent = true, uncertain = true, createdAtMs = 5, updatedAtMs = 6)
        store.save(listOf(j))
        assertEquals(listOf(j), FileJobStore(File(tmp.root, "jobs.json")).load())
    }

    @Test fun corruptStoresDegradeToEmptyInsteadOfCrashing() {
        val f = File(tmp.root, "bad.json"); f.writeText("{not json")
        assertTrue(FileJobStore(f).load().isEmpty()); assertTrue(FileAccountStore(f, box).load().isEmpty())
        assertEquals(Settings(), FileSettingsStore(f).load())
    }
}
