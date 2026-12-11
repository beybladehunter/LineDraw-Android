package com.linedraw.app.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.security.MessageDigest
import java.util.UUID

enum class AccountStatus { needs_login, active, expiring }

data class Account(
    val id: String,
    val sub: String,
    val displayName: String,
    val pictureUrl: String?,
    /** WebView 資料區（cookie／storage 隔離）的識別名稱。 */
    val profile: String,
    val idToken: String?,
    val expiresAtMs: Long?,
    /** 已為哪個到期時間發過「即將到期」「已到期」通知，避免重複（重啟後仍有效）。 */
    val warnNotifiedFor: Long? = null,
    val expiredNotifiedFor: Long? = null
) {
    /** 紀錄用的帳號識別：sub 的雜湊，不把 LINE 帳號識別原文放進資料庫。 */
    val recordKey: String get() = recordKeyOf(sub)

    override fun toString() = "Account(id=$id, name=$displayName, token=${idToken?.let(Mask::token)}, exp=$expiresAtMs)"

    companion object {
        fun recordKeyOf(sub: String): String =
            "acct:" + MessageDigest.getInstance("SHA-256").digest(sub.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
    }
}

/** 帳號上限是產品限制而非安全邊界（開源版原始碼公開，可被 fork 修改）。 */
data class AccountPolicy(val maxAccounts: Int?, val limitMessage: String = "已達帳號上限")

interface AccountStore {
    fun load(): List<Account>
    fun save(accounts: List<Account>)
}

class MemoryAccountStore : AccountStore {
    var data: List<Account> = emptyList()
    override fun load() = data
    override fun save(accounts: List<Account>) { data = accounts }
}

/** 帳號檔：idToken 以 [SecretBox] 加密後才寫入，其餘欄位為非機密資料。 */
class FileAccountStore(private val file: File, private val box: SecretBox) : AccountStore {
    @Synchronized
    override fun load(): List<Account> = runCatching {
        if (!file.exists()) return emptyList()
        val arr = Json.parseArray(file.readText()) ?: return emptyList()
        arr.mapNotNull { any ->
            @Suppress("UNCHECKED_CAST") val m = any as? Map<String, Any?> ?: return@mapNotNull null
            val token = m.str("idTokenEnc")?.let { runCatching { box.decrypt(it) }.getOrNull() }
            Account(
                id = m.str("id") ?: return@mapNotNull null, sub = m.str("sub") ?: return@mapNotNull null,
                displayName = m.str("displayName") ?: "LINE 使用者", pictureUrl = m.str("pictureUrl"),
                profile = m.str("profile") ?: return@mapNotNull null, idToken = token,
                expiresAtMs = if (token != null) m.long("expiresAtMs") else null,
                warnNotifiedFor = m.long("warnNotifiedFor"), expiredNotifiedFor = m.long("expiredNotifiedFor")
            )
        }
    }.getOrDefault(emptyList())

    @Synchronized
    override fun save(accounts: List<Account>) {
        val rows = accounts.map { a ->
            linkedMapOf<String, Any?>(
                "id" to a.id, "sub" to a.sub, "displayName" to a.displayName, "pictureUrl" to a.pictureUrl,
                "profile" to a.profile, "idTokenEnc" to a.idToken?.let(box::encrypt), "expiresAtMs" to a.expiresAtMs,
                "warnNotifiedFor" to a.warnNotifiedFor, "expiredNotifiedFor" to a.expiredNotifiedFor
            )
        }
        AtomicFile.write(file, Json.stringify(rows))
    }
}

/** 登入要作用的對象：新增帳號（附上預先配好的 WebView 資料區名稱），或對既有帳號重新登入。 */
sealed class LoginTarget {
    data class New(val accountId: String, val profile: String) : LoginTarget()
    data class Relogin(val accountId: String) : LoginTarget()
}

sealed class LoginOutcome {
    data class Added(val account: Account) : LoginOutcome()
    data class Updated(val account: Account, val duplicateOfNew: Boolean = false) : LoginOutcome()
    /** 重新登入時登入了不同的 LINE 帳號（sub 不符）。 */
    data class WrongAccount(val message: String) : LoginOutcome()
    data class LimitReached(val message: String) : LoginOutcome()
}

sealed class AddCheck {
    object Allowed : AddCheck()
    data class Blocked(val message: String) : AddCheck()
}

class AccountManager(
    private val store: AccountStore,
    val policy: AccountPolicy,
    private val sync: ClockSync,
    private val settings: () -> Settings,
    private val log: LogBuffer? = null,
    private val newId: () -> String = { UUID.randomUUID().toString() }
) {
    private val state = MutableStateFlow(store.load())
    val accounts: StateFlow<List<Account>> get() = state

    fun get(id: String): Account? = state.value.firstOrNull { it.id == id }
    fun bySub(sub: String): Account? = state.value.firstOrNull { it.sub == sub }
    fun newAccountId(): String = newId()

    // ── 狀態 ──
    fun remainingMs(a: Account, now: Long = sync.now()): Long? = a.expiresAtMs?.takeIf { a.idToken != null }?.minus(now)

    fun status(a: Account, now: Long = sync.now()): AccountStatus {
        val rem = remainingMs(a, now) ?: return AccountStatus.needs_login
        return when {
            rem <= 0 -> AccountStatus.needs_login
            rem <= settings().expiryWarnMin * 60_000L -> AccountStatus.expiring
            else -> AccountStatus.active
        }
    }

    /** 授權是否至少撐到 [atMs]（校正後的時間）。 */
    fun validUntil(a: Account, atMs: Long): Boolean = a.idToken != null && (a.expiresAtMs ?: 0) > atMs

    /** 可用的 token；到期或沒有就回 null（呼叫端不得再對該帳號送出請求）。 */
    fun usableToken(a: Account, now: Long = sync.now()): String? =
        a.idToken?.takeIf { (a.expiresAtMs ?: 0) > now }

    // ── 新增上限（只在「新增帳號」處強制）──
    fun checkCanAdd(): AddCheck {
        val max = policy.maxAccounts ?: return AddCheck.Allowed
        return if (state.value.size >= max) AddCheck.Blocked(policy.limitMessage) else AddCheck.Allowed
    }

    /**
     * 登入成功後呼叫。
     * - 新增：同一個 LINE 帳號（sub 相同）已存在 → 視為對該帳號重新登入；否則受帳號上限約束。
     * - 重新登入：sub 必須與原帳號相同，不同就拒絕（B4）。
     */
    @Synchronized
    fun completeLogin(target: LoginTarget, token: TokenResult): LoginOutcome {
        val c = token.claims
        val name = c.name?.takeIf { it.isNotBlank() } ?: "LINE 使用者"
        when (target) {
            is LoginTarget.Relogin -> {
                val old = get(target.accountId) ?: return LoginOutcome.WrongAccount("找不到要重新登入的帳號")
                if (old.sub != c.sub) {
                    log?.warn(LogEvent.LOGIN_FAIL, "重新登入的 LINE 帳號與原帳號不同，已拒絕", accountName = old.displayName)
                    return LoginOutcome.WrongAccount("登入的是另一個 LINE 帳號，請用原本的帳號登入（${old.displayName}）")
                }
                val upd = old.copy(displayName = name, pictureUrl = c.picture ?: old.pictureUrl, idToken = token.idToken,
                    expiresAtMs = c.expiresAtMs, warnNotifiedFor = null, expiredNotifiedFor = null)
                replace(upd)
                logOk(upd)
                return LoginOutcome.Updated(upd)
            }
            is LoginTarget.New -> {
                bySub(c.sub)?.let { old ->
                    val upd = old.copy(displayName = name, pictureUrl = c.picture ?: old.pictureUrl, idToken = token.idToken,
                        expiresAtMs = c.expiresAtMs, warnNotifiedFor = null, expiredNotifiedFor = null)
                    replace(upd)
                    logOk(upd)
                    return LoginOutcome.Updated(upd, duplicateOfNew = true)
                }
                (checkCanAdd() as? AddCheck.Blocked)?.let {
                    log?.warn(LogEvent.LOGIN_FAIL, "新增帳號被擋下：${it.message}")
                    return LoginOutcome.LimitReached(it.message)
                }
                val acct = Account(target.accountId, c.sub, name, c.picture, target.profile, token.idToken, c.expiresAtMs)
                state.value = state.value + acct
                store.save(state.value)
                logOk(acct)
                return LoginOutcome.Added(acct)
            }
        }
    }

    private fun logOk(a: Account) {
        val rem = ((a.expiresAtMs ?: 0) - sync.now()) / 1000
        log?.info(LogEvent.LOGIN_OK, "登入成功，授權剩餘約 ${rem / 60} 分 ${rem % 60} 秒", accountName = a.displayName)
    }

    /** API 回 401 或到期：清掉 token，帳號轉 needs_login。 */
    @Synchronized
    fun markNeedsLogin(id: String) {
        val a = get(id) ?: return
        if (a.idToken == null) return
        replace(a.copy(idToken = null, expiresAtMs = null))
    }

    @Synchronized
    fun markWarnNotified(id: String, exp: Long) { get(id)?.let { replace(it.copy(warnNotifiedFor = exp)) } }

    @Synchronized
    fun markExpiredNotified(id: String, exp: Long) { get(id)?.let { replace(it.copy(expiredNotifiedFor = exp)) } }

    @Synchronized
    fun remove(id: String): Account? {
        val a = get(id) ?: return null
        state.value = state.value.filterNot { it.id == id }
        store.save(state.value)
        return a
    }

    private fun replace(a: Account) {
        state.value = state.value.map { if (it.id == a.id) a else it }
        store.save(state.value)
    }
}
