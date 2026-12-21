# 高度儀

手機網頁 App：即時海拔高度、GPS 座標、氣溫、今日步數，以及台灣固定式測速照相提醒。

- 海拔、座標、氣溫全球可用；測速資料僅涵蓋台灣。
- 定位需要 HTTPS，以 GitHub Pages 發佈即可使用；手機開啟後可「加入主畫面」。
- 測速資料：內政部警政署「測速執法設置點」（政府資料開放平臺資料集 7320，政府資料開放授權條款第 1 版），`cameras.json` 為快照。
- 氣象與地形高度：Open-Meteo。地圖：OpenStreetMap、Leaflet。

## Android 懸浮視窗版

`android/` 是原生 Android App：以前景服務持續定位，並用可拖曳的懸浮視窗疊在其他 App（例如 Google 地圖）上方，顯示時速、海拔、氣溫與前方測速照相。

- 建置：`cd android && gradle assembleDebug`（需 Android SDK 34）。
- 已建置的 APK 放在 `download/altitude-overlay.apk`，為 debug 簽章。
- 自動更新：App 開啟時讀取 `download/version.json`，版本較新就下載並安裝 APK。發佈新版時要同時更新 `versionCode`、APK 與 `version.json`。
- 頁面：`MainActivity` 是主畫面（儀表板），`SetupActivity` 是首次使用說明與權限步驟，`SettingsActivity` 是設定，`TripActivity` 是行程紀錄。
- Google 地圖連動：`MapsWatcher`（無障礙服務，只偵測前景 App，不讀取畫面內容）在 Google 地圖到前景時啟動懸浮視窗。
