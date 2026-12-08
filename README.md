# 檔案管理

Android 雙欄檔案管理 App。主要在 Samsung Galaxy S26 Ultra（Android 16）上使用為目標。

- 雙欄瀏覽、複製／移動／重新命名／刪除、全機搜尋、依大小排序
- 解壓 zip（檔名編碼支援 UTF-8、Big5、GBK）
- 需要「所有檔案存取權」

## 建置

需要 JDK 17 與 Android SDK，在 `local.properties` 設定 `sdk.dir`。Windows 可直接雙擊 `開啟.cmd`（建置、產生 APK，有接手機就安裝），或執行 `gradlew assembleDebug`。
