# LineDraw Android 獨立版 1.0.0 驗證報告

驗證日期：2026-12-12。環境：macOS、JDK 17、Gradle 9.5、AVD `LineDraw_Result_Headless_API36`（Android 16／API 36、arm64、WebView 133）。
**沒有輸入任何 LINE 帳密、沒有登入真實 LINE、沒有對真實 LINE 端點送出 `POST .../draw`。** 真實登入與真實抽選只有使用者能做，見 [MANUAL_ACCEPTANCE.md](MANUAL_ACCEPTANCE.md)。

## 1. 指令與結果

| 指令 | 結果 |
| --- | --- |
| `./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug -Dorg.gradle.workers.max=2` | 建置成功；**182 項 JVM 單元／整合測試 0 失敗**；lint 0 error |
| `ANDROID_SERIAL=emulator-5562 ./gradlew :app:connectedDebugAndroidTest` | **2 項裝置端測試通過**（[androidTest-result.xml](androidTest-result.xml)） |

182 項 JVM 測試分布：核心層 120（協定與授權網址 20、活動編號 10＋真實 lin.ee 1、重試狀態機 17、授權邊界 B1–B9 22、排程與鬧鐘計畫 18、帳號與儲存 13、log 與時鐘 11、對本機假 LINE 的端對端 8）＋資料層與來源 62（Funbox 解析與真實頁面 25、同步身分 11、篩選與時間 20、Room 遷移與紀錄 2、使用須知 4）。

## 2. 規格 §11 對照

| 規格要求 | 證據 |
| --- | --- |
| PKCE 與授權網址 | `ProtocolTest`：RFC 7636 測試向量、verifier 64 字元／state 22 字元、授權網址逐字比對（參數順序、`%20`、無 nonce） |
| token 回應與 JWT 解析（含 exp） | `ProtocolTest`：表單欄位順序與 `appId` 大小寫不對稱、Content-Type、`exp`／`iat`／`sub`／`name`／`picture`、壞 JWT |
| key 解析（含 4 筆真實 lin.ee） | `KeyResolveTest`（假轉址鏈：8 次上限、相對轉址、外部網域、編碼 `liff.state`）；`RealLinEeTest` **對 4 筆真實 lin.ee 做真實轉址查詢**，全部解析為規格表的活動編號 |
| 重試狀態機 | `RetryEngineTest`：503×N 後 200、503 用盡（含預設 30 次）、401 中途、逾時後先查狀態發現已抽過（不重送）、逾時後仍未抽則重送一次、重試關閉、間隔與次數設定生效、502／504／網路錯誤重試、400／403／404／410／500 終止並顯示原始回應 |
| 授權邊界 B1–B9 | `AuthBoundaryTest`（假時鐘＋假 HTTP）：B1 到期前提醒與到期提醒（且重啟不重複）、B2 三色、B3 排程晚於授權（HH:mm 訊息、T−15 通知、T−90 跳過、登入後恢復）、B4 到期前通知一次／到期立即停止／10 秒檢查／sub 不符拒絕／同 sub 自動接續（保留次數、先查狀態）／活動結束與次數用盡不接續、B6、B7、B8、B9 |
| 排程（預檢、開火、重啟恢復） | `SchedulerTest`：GET 在 T−90 秒、第一次 POST 恰在 T（虛擬時間 0 ms 誤差）、預檢失敗 T−2 秒補查、裝置時鐘快 3 秒仍準點、重啟後恢復與重啟後先查狀態、錯過活動結束不補抽、並行上限 5／同帳號依序 |
| 帳號上限 | `AccountStorageTest`：上限 1（第二個被擋、訊息「開源版只支援 1 個 LINE 帳號」）、重新登入與同 sub 不受限、無上限策略可加 12 個 |
| 來源解析（真實＋fixture） | `FunboxLiveTest`：**真實 Funbox 148 筆、74 間店**；`ParserTest`：2026-12-12 真實頁面快照（164 個 `data-draw-id`、8 列待補、148 列可解析）與歷史快照 |
| log 遮罩 | `LogClockTest`：JWT、Bearer、`code=`、`code_verifier`、JSON 欄位、長不透明字串都遮罩；保留 2000 筆 |
| 本機假伺服器端對端 | `EndToEndTest`（真實 OkHttp＋真實時鐘＋本機 socket）：PKCE 登入流程、第一次 POST 在 T 的 −5…+250 ms 內且帶 `Content-Length: 0`（假伺服器對沒有它的 POST 回 411）、503 重試、逾時後先查狀態不重送、401 暫停與同 sub 接續、被撤銷的 token、log／`toString` 不含任何機密 |

## 3. 模擬器實測（API 36）

使用 debug 建置專用的假伺服器端點（`scripts/fake_line_server.py`，`http://10.0.2.2:18765`）。登入走**真實的 App 內 WebView**：WebView 載入授權網址 → 假授權頁 302 回固定的 `https://coupon.line-apps.com/liff/…` → App 攔截（阻止載入）→ 驗證 state → 換 token → Keystore 加密保存。

| 項目 | 結果 | 證據 |
| --- | --- | --- |
| 真實 Funbox 同步 | **「同步 148 筆」** | [04](04-draw-sync-success.png)；同一輪發現舊解析器遇到 8 列「待補網址」會整份失敗（[04a](04a-sync-FAILED-before-parser-fix.png)），已修正 |
| WebView 登入（攔截 redirect、PKCE、換 token） | 成功，帳號列出現並倒數 | [06](06-account-logged-in.png) |
| 帳號上限 1 | 擋下並顯示「開源版只支援 1 個 LINE 帳號」 | [07](07-account-limit.png) |
| 授權剩餘倒數與三色／過期 | 正常綠色、過期紅色「已過期」 | [06](06-account-logged-in.png)、[17](17-account-expired.png) |
| 設定頁預設值 | 自動重試開、3 秒、最多 30 次（含第一次）、10／15 分鐘、通知開 | [08](08-settings-defaults.png) |
| 手動新增、立即抽、503 重試 | 503×3 後第 4 次 WON；伺服器端收到的 POST 都帶 `Content-Length: 0`（無 411），間隔 3.0 秒 | [10](10-schedule-retrying.png)、[11](11-schedule-done.png) |
| 排程畫面 | 倒數、狀態、嘗試次數 n/N | [13](13-schedule-armed.png) |
| 401 暫停 → 重新登入 → 自動接續 | 暫停（2/30）、橫幅「請重新登入」；重新登入後自動接續，第 3 次完成 | [16](16-schedule-paused-login.png)、[20](20-schedule-resumed-done.png)、[21](21-log-pause-resume.png) |
| 重新登入 sub 不符 | 拒絕：「登入的是另一個 LINE 帳號…」，原帳號不變 | [18](18-relogin-wrong-account.png)、[19](19-account-relogin-ok.png) |
| **背景準點** | 排程在 02:45:00，App 在背景：伺服器收到 POST 的時間是 **02:45:00.209**（T＋0.2 秒，含網路與時鐘估計誤差）。另一輪 09:24:00，螢幕關閉：精確鬧鐘 09:22:00 喚醒前景服務並持有 WakeLock，`PREFLIGHT` 於 09:22:30.010、T−2 秒補查、`FIRE` 於 09:24:00.004（偏差 3 ms） | [emulator-run-log.txt](emulator-run-log.txt)、[22](22-schedule-after-background-fire.png) |
| 背景中的網路錯誤與 401 | 該輪假伺服器剛好中斷：每 3 秒重試、之後伺服器重啟使 token 失效 → 暫停；重新登入後接續完成（18/30） | [emulator-run-log.txt](emulator-run-log.txt) |
| 精確鬧鐘 | 未授權時鬧鐘是不精確視窗（實測 `window=+5m36s`）；授權（`appops`）後權限變更廣播讓 App 重排，全部變成精確（`window=0`，`exactAllowReason=permission`） | `dumpsys alarm` |
| 開機恢復 | `adb reboot` 後不開 App：行程由 BOOT_COMPLETED 啟動，鬧鐘重新註冊，排程任務仍在 `waiting`；**重開機前建立的 09:40 排程隨後準時開火、完成（LOST），並在 `results` 頻道發出系統通知「抽選結果」**（`dumpsys notification` 可見） | `dumpsys alarm`、`jobs.json`、`dumpsys notification` |
| 從 0.1.3 升級 | 以 0.1.3（versionCode 4）建立資料庫並植入 4 筆舊紀錄，覆蓋安裝 1.0.0（versionCode 5）：紀錄全保留、唯讀顯示於「舊版紀錄」，並要求重新同意使用須知 | [23](23-upgrade-reconsent.png)、[24](24-upgrade-legacy-records-kept.png) |
| Keystore 加密 | 帳號檔無 token 明文（`eyJ` 出現 0 次）；金鑰不可匯出（androidTest） | `accounts.json`、`DeviceSecurityTest` |
| WebView 資料區隔離 | 兩個資料區 cookie 互相看不到（androidTest）；移除帳號時 Chromium 回「Cannot delete in-use profile」→ 記入待刪清單，下次啟動補刪（裝置實測：登入後 `[Default, acct-…]` → 移除後 pending → 重啟後 `[Default]`） | `DeviceSecurityTest`、`adb logcat` |

## 4. 沒有驗證的項目（誠實列出）

- **真實 LINE 登入頁在 App 內 WebView 是否一路正常**（QR、4 位數登入者身分認證碼、同意頁、可能的 WebView 風控）。模擬器只驗證了「攔截 redirect → 換 token」這段 App 端邏輯，登入頁本身是 LINE 的。
- **優惠券 API 對本 App 請求的回應**：真實伺服器（含 Akamai）對 OkHttp 預設 User-Agent、`Content-Length: 0` 的 POST 是否接受，只有真實抽選能證明。假伺服器模擬了 411，但真實行為未驗證。
- **真實的 503／逾時行為與重試預設值**是否合理（規格 Phase 0-B 另案）。
- **實體手機**：Doze 深度休眠、各家廠商電池管理（小米／OPPO／三星等）、鎖屏通知顯示。模擬器上驗證了精確鬧鐘叫醒前景服務並持有 WakeLock，但沒有實機。
- **系統通知**：只在 `dumpsys notification` 確認「抽選結果」通知確實送出；授權到期／重新登入等提醒類通知沒有逐一在通知欄實際看過（見 MANUAL_ACCEPTANCE）。
- **`SCHEDULE_EXACT_ALARM` 引導流程**：模擬器上用 `appops` 授權；系統設定頁的人工授權畫面未實測。
- 手機時鐘偏差警示的 UI：偏差估計與警示邏輯有單元測試，但沒有在模擬器上把時間調偏後截圖。

## 5. 與規格不同之處

1. **B3 的 T−reloginLead 提醒只在「授權仍撐不到 T＋60 秒」時才發**（授權足夠時不打擾）。規格條列可讀成無條件，這裡取前者。
2. **預檢失敗的補查**：預檢（T−90 秒）沒取得狀態時，會在 T−2 秒再查一次，讓 T 時刻的第一個 POST 不必先等 GET（兼顧 B8 與準點）。
3. **App 長時間沒執行而錯過預定時間**：活動沒有結束時間且延遲超過 10 分鐘就放棄、不補抽（規格未定義，避免過久之後突然抽）。
4. **精確鬧鐘只宣告 `SCHEDULE_EXACT_ALARM`**（使用者在系統設定授權），沒有宣告 `USE_EXACT_ALARM`（本 App 不是鬧鐘／行事曆）。未授權時退回不精確鬧鐘並在 UI 提示。
5. 通知種類在規格的五種之外多了 `job_skipped`／`job_result`／`job_resumed`（Android 版需要）。
6. 手動新增的活動沒有起訖時間（優惠券 API 回應欄位沒有），所以只能「立即抽」或「指定時間」，B9 的開始／結束檢查只對 Funbox 清單的活動生效。
7. 修正了既有的 Funbox 解析器（略過「待補網址」占位列），因為真實頁面會讓舊解析器整份失敗。
8. 模擬器：共用的 `LineDraw_API_36` 同時被 VIP 版代理操作（互相搶前景與輸入），改在另一個 AVD（`LineDraw_Result_Headless_API36`、無視窗）上驗證，驗證完已關閉。

## 6. 1.0.1 更新驗證（2026-12-12）：手動貼上多筆、全選、底部列、內建測試活動

回報的問題與處理：

| 問題 | 原因 | 處理 |
| --- | --- | --- |
| 全選一次只能選 20 個 | **沒有數量上限**。真實 Funbox 清單 148 筆中有 128 筆已截止（不能抽），能選的只有 20 筆，剛好是 20；沒有任何地方截斷 | 全選維持不限數量；清單上方顯示「全選（N）」與「另有 M 筆不能選取」及原因；用 500 筆資料單元測試驗證 |
| 手動貼上連結後直接跳出抽選對話框 | 貼上後立刻進入排程流程 | 改成只歸檔進清單：可一次貼很多個（換行、空白、逗號、豎線分隔皆可），顯示「已加入 N 個・M 個本來就在清單裡・K 個失敗」，失敗的留在輸入框；不再自動抽選 |
| 底部的 bar 跑版 | 見各版說明 | 見下 |
| 預設測試抽選網址 | — | 內建 10 個測試活動（離線可用、不重複加入、刪除後不加回、同步不動它們） |

**底部 bar（開源版）**：標準 Material 分頁列在一般尺寸下沒有問題；但在窄螢幕（360dp）加大字體（1.3 倍）實測時，「已選 N 筆」浮動操作列的說明文字被按鈕擠成三行、整條列被撐高（修正前截圖 28）。已改為單行、放不下就省略、按鈕文字不換行（修正後截圖 29）。
**實測**（模擬器 API 36，本機假資料，沒有連真實 LINE）：同步真實 Funbox 後清單 158 筆（148＋10 測試），「全選可抽（30）」＝20 筆未截止＋10 筆測試活動，點選後顯示「已選 30 筆」與「清除」，操作列與分頁列不重疊（截圖 25、26）；一次貼 3 個（2 個已存在、1 個壞連結）→「已加入清單 0 個・2 個本來就在清單裡・1 個失敗」，沒有彈出抽選對話框（截圖 27）。
單元測試 194 項 0 失敗（新增 `ManualCatalogTest` 9 項、`SelectionTest` 3 項）。

**沒有驗證**：用真實 LINE 帳號實際抽這 10 個測試活動；實體手機上的底部列外觀。
