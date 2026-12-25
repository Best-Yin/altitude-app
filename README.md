# 高度儀

手機網頁 App：即時海拔高度、GPS 座標、氣溫、今日步數，以及台灣固定式測速照相提醒。

- 海拔、座標、氣溫全球可用；測速資料僅涵蓋台灣。
- 定位需要 HTTPS，以 GitHub Pages 發佈即可使用；手機開啟後可「加入主畫面」。
- 測速資料：內政部警政署「測速執法設置點」（政府資料開放平臺資料集 7320，政府資料開放授權條款第 1 版）。`cameras.json` 由官方清單直接產生，並把每支相機對到實際道路。
- 道路資料：© OpenStreetMap 貢獻者（ODbL），經 Overture Maps 取得，只用來產生 `cameras.json` 內每支相機的接近路線。
- 氣象與地形高度：Open-Meteo。地圖：OpenStreetMap、Leaflet。

## Android 懸浮視窗版

`android/` 是原生 Android App：以前景服務持續定位，並用可拖曳的懸浮視窗疊在其他 App（例如 Google 地圖）上方，顯示時速、海拔、氣溫與前方測速照相。

- 建置：`cd android && gradle assembleDebug`（需 Android SDK 34）。
- 已建置的 APK 放在 `download/altitude-overlay.apk`。
- 簽章：1.15 以前用存放庫內公開的 `android/debug.keystore`。1.16 起改用私有的正式金鑰，金鑰只放在存放庫的加密設定（`RELEASE_KEYSTORE_B64`、`RELEASE_KEYSTORE_PASSWORD`），不進版本庫。為了能直接覆蓋舊版，發佈檔同時帶舊金鑰簽章與 `android/signing/lineage.bin`（舊金鑰移交給新金鑰的證明）；Android 13 以上之後只認正式金鑰。
- 發佈：調高 `android/app/build.gradle` 的 `versionCode`、`versionName` 後推上 `main`，`.github/workflows/release-android.yml` 會測試、建置、簽章並更新 `download/`。
- 自動更新：App 開啟時讀取 `download/version.json`，版本較新就下載並安裝 APK。發佈新版時要同時更新 `versionCode`、APK 與 `version.json`。
- 頁面：`MainActivity` 是主畫面（儀表板），`SetupActivity` 是首次使用說明與權限步驟，`SettingsActivity` 是設定，`TripActivity` 是行程紀錄。
- Google 地圖連動：`MapsWatcher`（無障礙服務，只偵測前景 App，不讀取畫面內容）在 Google 地圖到前景時啟動懸浮視窗。
- 測速提醒邏輯：`AlertEngine`（逐筆定位判斷接近、即將到達、通過、重新進入，以及區間均速）、`SpeechQueue`（語音未就緒或失敗時的處理）、`CameraStore`（測速資料更新）都不依賴 Android，可在電腦上重播模擬行程測試：`cd android && gradle testDebugUnitTest`。
- 測速資料更新：App 每天讀取 `data/cameras-meta.json`，日期較新就下載 `cameras.json`，核對檢查碼與筆數後才取代舊資料；失敗時沿用最後一份可用資料。更新 `cameras.json` 後要執行 `python3 tools/make_camera_meta.py`。
- 測速點對道路：`python3 tools/fetch_roads.py official.csv roads.pkl` 下載相機周邊道路，`python3 tools/build_cameras.py official.csv roads.pkl` 產生 `cameras.json`（第 7 欄是每個行車方向的接近路線）與 `docs/camera-roads.md`。App 只在車子開在接近路線上、朝相機行駛時才提醒，距離沿道路計算；沒有對到道路的少數相機才退回直線判斷。
- 區間測速資料的限制與逐筆檢查結果見 `docs/section-audit.md`（由 `SectionAuditReport` 測試產生）。
