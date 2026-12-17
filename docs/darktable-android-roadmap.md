# darktable Android — Engineering Roadmap for Codex

- 專案：[`togekk39/darktable-android`](https://github.com/togekk39/darktable-android)
- 基準分支：`master`（不是 `main`）
- B1 開發基準為 `a445b6f0fe546a6f85d08a8d8fe04de6578cfde5`（PR #18 合併後的 master）。
- 規劃基準：2026-12-13 專案驗收；開工前必須重新確認最新 `master` 與實際工作分支。
- 目標：在保留官方 darktable 演算法與桌面建置的前提下，建立穩定、非破壞式、適合手機觸控的原生 Android RAW 編輯器，逐步達成桌面版核心修圖功能對等。

> **B1 完整驗收待測，B2 已開始驗證 RAF 預覽最佳化。** 使用者已回報 A2 實機測試通過。每個子階段原則上獨立建立可審查的 PR，完成驗收後再進入下一階段。本次在 #22 一併測試 RAF 候選版本，完整驗收仍需同一台實機的基準與候選版本數據。未執行的測試不得列為通過，失敗結果須保留。

## 0. PR #15 規劃時的基準與限制

| 領域 | 基準狀態 | 證據與限制 |
|---|---|---|
| 原生引擎 | 已整合原始 darktable pixelpipe、RAW 解碼、編輯與輸出 | 不是 Kotlin 模擬影像處理公式；最新 APK 的真機行為仍待驗證 |
| 上游隔離 | 官方來源固定於 `1c4eaea9df6dbe8336449ca297acbb0120d8e968`；Android 整合集中在 `mobile/` | PR #14；建置時套用經審查的 patches；實際最新上游版本須另外查核 |
| 編譯與發布 | PR #15 的 signed `dev-latest` 已包含 ARM64 引擎 | 最新 push 的 Android CI 與 development release workflow 成功；普通桌面 CI 在該次 push 被略過 |
| 工具控制 | 81 種模組的參數政策，511 個 scalar 欄位與最多 440 個 array components | 共 951 個可能的數值欄位；不等於 81 種模組皆有完整 UI 或皆已在手機驗證 |
| RAW | 六個官方 GoPro GPR 樣本通過 host 編輯及全解析度輸出測試 | 先前 ARM64/API 28 模擬器曾以特殊執行與虛擬計時設定完成部分 JNI 測試；不能視為最新 APK 的一般裝置驗證 |
| 輸出 | JPEG、PNG、TIFF 等原生輸出路徑；XCF 亦已整合 | 尚有多種 codec 和輸出選項未啟用／未驗證 |
| 編輯歷史 | Session Undo/Redo（64 步）、多模組實例基本功能 | 跨 App 重啟、跨裝置 XMP 互通與完整多實例工作流程仍需確認 |
| Lensfun | HERO10/HERO11 已有校正資料；HERO12 Black 無對應資料 | 不可自動套用其他 GoPro 型號作為假校正 |
| 最新裝置驗證 | PR #15 記錄 ARM64 模擬器未完成開機 | 不能將 APK 打包成功宣稱為手機端的完整修圖成功 |

### 必讀現有文件與驗證紀錄

- [`mobile/UPSTREAM_INTEGRATION.md`](https://github.com/togekk39/darktable-android/blob/master/mobile/UPSTREAM_INTEGRATION.md)
- [`mobile/CONTROL_PARITY.md`](https://github.com/togekk39/darktable-android/blob/master/mobile/CONTROL_PARITY.md)
- [`mobile/dependencies/FORMAT_PARITY.md`](https://github.com/togekk39/darktable-android/blob/master/mobile/dependencies/FORMAT_PARITY.md)
- [`mobile/dependencies/PORTING_STATUS.md`](https://github.com/togekk39/darktable-android/blob/master/mobile/dependencies/PORTING_STATUS.md)
- [`android/README.md`](https://github.com/togekk39/darktable-android/blob/master/android/README.md)
- [`android/NATIVE_ENGINE_TESTS.md`](https://github.com/togekk39/darktable-android/blob/master/android/NATIVE_ENGINE_TESTS.md)
- [`android/PREBUILT_ENGINE.md`](https://github.com/togekk39/darktable-android/blob/master/android/PREBUILT_ENGINE.md)
- [`android/ADVANCED_CONTROLS.md`](https://github.com/togekk39/darktable-android/blob/master/android/ADVANCED_CONTROLS.md)
- [`android/LENS_CORRECTION.md`](https://github.com/togekk39/darktable-android/blob/master/android/LENS_CORRECTION.md)
- [`PR #14`](https://github.com/togekk39/darktable-android/pull/14)、[`PR #15`](https://github.com/togekk39/darktable-android/pull/15)
- 基準 CI：[Android CI](https://github.com/togekk39/darktable-android/actions/runs/44692621559)、[signed development release](https://github.com/togekk39/darktable-android/actions/runs/44692621616)

文件可能保留早期測試紀錄；一律以目前程式碼、對應 commit 的測試結果和實際 APK 為準，不能只讀 README 就宣稱已完成功能。

## 1. Non-negotiable architecture and product requirements

1. **官方原始碼隔離**：不得直接修改或長期 fork 一套上游演算法。維持 `mobile/`、Android adapters、`mobile/patches/`、`upstream-lock.json` 與 build-tree source assembly。上游更新採獨立 PR；不得只重算雜湊或關閉相容性檢查。若確實需上游修改，先證明必要性，保持最小 patch，並補回歸測試。
2. **原始影像品質**：所有 RAW 解碼、像素運算、色彩管理、模組參數語意、遮罩、history 與輸出使用原始 darktable 路徑。Android UI 只負責互動、狀態管理及橋接。不可用 JPEG thumbnail、Android Bitmap filter 或 GPU shader 假裝完成真正的原生處理。
3. **非破壞式與離線優先**：不修改原始 RAW。App 核心修圖不需要網路或雲端。匯入使用 SAF/content URI 與私人快取；任何外部 sidecar 寫入或覆寫須有明確授權。輸出失敗、取消、空間不足不能破壞原檔、既有輸出或已提交編輯。
4. **Android UI**：保留既有原生 Android 固定預覽／工具分區與四個底部頁籤；保留工具開關、工具搜尋、繁體中文（台灣）、拉美西班牙文及既有主題。以觸控操作達成原生模組功能，不移植整個 GTK 桌面介面。
5. **ARM64 與建置**：保持現有 `arm64-v8a`、API 26 最低基準、已鎖定的 NDK 與工具鏈（除非經獨立相容性驗證調整）。保持 16 KiB ELF/ZIP alignment 與 APK runtime staging/hash 驗證。明確區分 dependency-only build 與 engine-enabled build，不將 stub APK 當成可用修圖版。
6. **測試不能倒退**：不得刪除有效測試、降低像素比對容許值、以 mock 取代必要的原生測試、吞掉 native error 或放寬安全檢查來換取綠色 CI。新測試需涵蓋成功與失敗路徑。不可提交 APK、簽署金鑰、私人照片、測試機敏感日誌或建置產物。
7. **階段性審查**：不混合大型上游更新、UI 重構、效能與新 codec。每個 PR 說明範圍、風險、來源、驗收證據及尚未驗證項目。若發現既有重大 bug，可先開最小修復 PR，再重回 roadmap。

## 2. Roadmap overview

| Phase | 建議 PR | 目標 | 優先度 | 必要前置 |
|---|---|---|---|---|
| A — Runtime & E2E | A1、A2 | 可重現的最新引擎 APK 裝置端驗證 | P0 | 目前 master |
| B — Performance & Reliability | B1、B2 | 可量測的流暢度、記憶體、穩定性 | P0 | A 的裝置基準 |
| C — Persistence & XMP | C1、C2 | 跨工作階段的非破壞式編輯、桌面互通 | P0 | A；B1 基準 |
| D — Mobile Editing UX | D1、D2、D3 | 預覽、裁切、遮罩與進階工具觸控對等 | P1 | A–C 核心安全性 |
| E — Hardware Acceleration | E1、E2 | 在支援硬體上驗證 GPU 與 CPU fallback | P1 | B 的效能基準 |
| F — Formats & Optics | F1–F3 | RAW 格式矩陣、選配 codec、鏡頭資料 | P1/P2 | A、B、C |
| G — Photo Workflow | G1、G2 | 預設集、多實例及多張照片工作流程 | P2 | C、D |
| H — Release & Maintenance | H1 + 持續 | Beta/stable 門檻、上游更新與回歸 | P0/P1 | 核心里程碑達成 |

P0 = 發布阻斷或資料安全；P1 = 核心體驗；P2 = 延伸功能。優先度不代表應同時實作。每個新 PR 從最新已合併的 `master` 開始。

## Phase A — Android Runtime & End-to-End Validation

### A1 — Reproducible engine-enabled APK and instrumentation

[PR #17](https://github.com/togekk39/darktable-android/pull/17) 已合併。建置方式與當時的測試範圍見 [A1 紀錄](../android/NATIVE_ENGINE_TESTS.md#phase-a1)。

- 讀取實際 Gradle flavors、prebuilt engine route、runtime staging、CI/release workflows 與現有 instrumentation tests；重新確認最新 commit、上游 lock、APK build variant、ABI、API floor。
- 以目前官方鎖定的 bootstrap 建立完整 engine-enabled main/test APK；驗證 APK 簽章、native libraries、runtime assets、ABI、ELF/ZIP alignment、必要 symbols、asset SHA-256。維持 release 簽章的既有權限邊界；CI 不應公開 keystore。
- 優先重用已存在的 JNI 與 Compose 測試，不要另造一套平行工具。建立可重現的裝置測試入口和簡潔的結果報告，保留確切測試指令、fixture hash、APK hash、commit、API level、ABI 與原生版本。
- 調查 PR #15 模擬器開機失敗：檢查硬體加速／host 架構、system image、adb boot completion、logcat、啟動逾時與資源。不得用 x86 測試來替代 ARM64 原生執行證據；不得將特殊 single-step/fixed-clock 模式的結果視為真實效能。
- 對已有的 GPR、PNG fixtures 補足可執行的 smoke test：安裝 → 啟動 → runtime 初始化 → 確認引擎 capability → RAW open → 原生預覽 → 曝光變更 → Undo/Redo → 原生 PNG/JPEG 輸出 → close/reopen → source hash 不變。若既有測試已涵蓋，直接重用與強化。
- 測試 engine unavailable、missing runtime asset、invalid RAW 和取消時的清楚錯誤狀態；不能靜默退回 stub、卡死或顯示未處理的照片作為成功結果。

**A1 驗收條件**

- [ ] 最新 master 的 signed/reproducible engine-enabled APK 或等價受驗證的測試 APK 可建立，並能依現有 verifier 驗證完整 runtime。
- [ ] 對應 commit 的 Android unit tests、Lint、runtime tooling 與 host native tests 通過；desktop adapter Debug/Release 不倒退。
- [ ] 至少有可執行的 ARM64 instrumentation 測試與完整測試指令；若環境可啟動 Android，實際執行並保存結果。
- [ ] 若裝置或模擬器仍無法開機，標記 `BLOCKED — Android execution`，附失敗證據及實機操作方式；不得宣稱已完成 A2 或整個 Phase A。
- [ ] 本 PR 不新增修圖模組、不改變 pixelpipe 演算法、不引入新 codec、不更新上游 revision。

### A2 — Physical-device acceptance and real UI workflow

> [PR #18](https://github.com/togekk39/darktable-android/pull/18) 已合併，**A2 實機驗收通過**（使用者回報）。未提供該次實測的 APK 雜湊、裝置資訊或逐項報告。保留[先前本機未連上手機的紀錄](../android/NATIVE_ENGINE_TESTS.md#phase-a2)，不推定其他裝置、頁面大小或個別例外情境已通過。

- 在至少一台可用的 ARM64 實體 Android 手機，以相同 commit 的 engine-enabled APK 執行完整 UI 測試，而不只測 JNI。其他 API 或 16 KiB page-size 裝置依可用設備擴大驗證；無設備須列為 coverage gap。
- 測試 Android 文件選擇器、檔案管理員 Share、無副檔名 URI、實際 GPR、曝光／白平衡／AgX、裁切、Undo/Redo、全解析度輸出、匯出到外部儲存位置及輸出檔重新開啟。
- 檢查旋轉、App 背景／前景、Activity 重建、取消、關閉照片、連續開啟不同照片、權限失效、低儲存空間與破損檔案。此階段驗證現有 session 行為；跨程序恢復功能交給 Phase C，不混淆功能缺口與崩潰。
- 全程記錄實際 APK SHA-256、裝置／Android API、page size、處理結果、原檔 SHA-256、輸出尺寸及是否發生 crash、ANR、native exception。可用授權測試圖檔，不要求上傳私人照片。

**Phase A gate：** 必須有最新程式碼的真實裝置端執行證據，至少完成一次從匯入到原生全解析度輸出的完整 UI 流程，原檔保持不變，且核心功能無阻斷性問題。若沒有實體裝置，允許開發 A1 或其他獨立修正，但不可將 Phase A 標為完成或進入正式發布認證。

## Phase B — Performance, Memory & Runtime Reliability

### B1 — Benchmark and diagnostics baseline

> **進行中，等待完整 ARM64 實機數據。** 依 [B1 指令](../android/NATIVE_ENGINE_TESTS.md#phase-b1) 準備已驗證的 devDebug 主程式與測試 APK。用[同一台手機連續量測](../android/NATIVE_ENGINE_TESTS.md#measure-one-phone) GPR、DNG、RAF，將三組結果保存於 `b1.json`。取得完整基準後，以同一台手機量測候選版本並[離線比對](../android/NATIVE_ENGINE_TESTS.md#compare-two-complete-suites-offline)。先前 A2 的操作結果不提供 B1 計時數據。上游維持 `932be3daa01f0d1bb765bcf2bb868acfcb995fb7`。

- 在真實 ARM64 裝置上建立可重複的效能基準，固定 APK、樣本、預覽尺寸、處理模組、裝置溫度／供電與 CPU/OpenCL 狀態。以實際像素數記錄 GPR/DNG/RAW 樣本，涵蓋小、中、大照片。
- 分別量測 cold/warm startup、首次 RAW preview、參數調整至更新畫面的延遲、Undo/Redo、全解析度 export、peak RSS/PSS、CPU、ANR、記憶體及 cache/disk 使用量。提供多次測試的 p50/p95（樣本數需足以支持解讀），不得使用虛擬模擬器時間作真實效能。
- 調查舊文件提及的 PNG first-preview anomaly：先確認現行 master 是否仍可重現；如存在，釐清原因並保持原始數值演算法，不能單靠測試 prime 掩蓋 production 問題。
- 加入有界、可關閉且不含私人檔名或影像內容的診斷紀錄；測量 instrumentation 本身的開銷。

沒有電腦時，可在含引擎的開發版首頁開啟[「RAW 效能測試」](../android/NATIVE_ENGINE_TESTS.md#test-on-the-phone)，按「開始快速測試」後儲存 `b1.json`。快速測試每張樣本執行一次。完整測試每張做 20 組配對才產生百分位數。遇到發熱或記憶體警告時會停止，同一版可從已完成的進度續測。`darktable.android.on-device.v2` 分別標示快速測試與分段結果。冷暖啟動、完整當機與 ANR 紀錄和獨立 APK 查驗仍需外部工具，完整 B1 驗收維持待測。

### B2 — Optimize measured bottlenecks

先依實機快速測試與原生引擎的分段計時，改善 X-Trans RAF 首次預覽、曝光調整、復原與重做。使用[同機快速測試](../android/NATIVE_ENGINE_TESTS.md#check-raf-preview-speed)確認預覽尺寸、像素摘要、操作耗時及記憶體變化。完整 Phase B 驗收仍待測。

- 只修有量測依據的瓶頸：JNI buffer ownership、重複配置／複製、preview 工作排程、native session lifecycle、取消與過期結果、cache 管理、執行緒與原生記憶體。
- 預覽採合理尺寸、優先更新可見內容、最新請求優先；適當 coalesce 快速手勢輸入，但保持每次有效手勢的原生 history 語意。匯出仍走全解析度 pipeline，不能用縮圖替代。
- 測試長時間編輯、反覆切圖、export 與 preview 競爭、背景與低記憶體事件。清理舊 runtime/cache 必須保護活躍 session 與可恢復編輯引用的資產。

**Phase B gate：** 使用同一台實體裝置、同一組 fixture 與同一畫質設定提供改善前後數據；已識別瓶頸有證據支持的改善，無新的像素／history regression、未界定的記憶體持續成長、crash 或 ANR。不得以任意固定毫秒數或百分比假造驗收；效能門檻依 B1 基準訂定。

## Phase C — Persistent Non-destructive Editing & XMP Interoperability

### C1 — Persistent editing sessions and recovery

- 先審查 native history、SQLite、現有 sidecar discovery、private session storage 及 URI permission 管理；重用原生資料格式，而非另建無法對等轉換的 Kotlin 影像歷史模型。
- 將原生編輯歷史、模組 instance、mask、必要的匯入 LUT／overlay／raster 資產等安全持久化。採用 transactional/atomic save 或等效方案，防止半寫入與引用失效。
- 支援 App 重啟、程序被終止、Activity 重建後重新開啟同一照片；驗證原生歷史及渲染一致。區分「已提交編輯歷史」與「session Undo/Redo stack」；跨工作階段 Undo/Redo 依實際設計決定，不可假稱已有此功能。
- 對重複檔名、不同內容、來源移動／失效、權限撤回、cache eviction、儲存空間不足、App 更新、資料庫 schema 變更有明確行為。不得靜默覆寫另一張照片的歷史。持久 URI 授權僅在 provider 支援時取得；否則提供重新選取或清楚的恢復路徑。

### C2 — Native XMP import/export and desktop round-trip

- 重用官方 sidecar 讀寫／歷史序列化，不自行發明不相容 XMP；確認現行上游同時需要的其他 sidecar 資料（例如 `.dtdata`）與外部資產引用範圍。
- 預設把編輯資訊留在 App 私有空間；需要寫到照片旁或輸出 XMP 時，由使用者透過適當 Android 授權明確選擇。既有 sidecar 的衝突、更新版本與不支援操作必須提示，不破壞其內容。
- 以相同上游 revision 的 desktop darktable 驗證 Android → desktop → Android；涵蓋曝光、AgX、白平衡、曲線、多模組實例、參數遮罩與繪製遮罩。固定 color profiles、render settings、尺寸、演算法版本及比較容許值；記錄不支援的外部資產或 legacy/flexi masks。
- 驗證 imported desktop histories 不因 Android 尚未提供全部 UI 控制而被截斷。無法安全編輯的內容採保留／唯讀或明確提示，不默默清除。

**Phase C gate：** 同一張原始照片在 Android 程序重啟後可恢復編輯；桌面與 Android 經已驗證的 native sidecar 往返後維持原生模組身份、順序、參數、遮罩及等價輸出，原檔 hash 不變。無法互通的項目有精確限制說明，不能宣稱完整 XMP parity。

## Phase D — Mobile Editing UX & Advanced Control Parity

### D1 — Preview navigation and geometry

- 驗證並補足 pinch-to-zoom、pan、double-tap、fit/100% 檢視、縮放狀態與預覽更新的關係。明確區分顯示縮放和輸出裁切。
- 建立直接在照片上的 crop overlay、邊角拖曳、固定比例、旋轉、水平校正，並使用該模組原始 input ROI 與 native coordinate transforms；保留精確數值輸入。
- 加入已可由原生資料支持的 histogram／clipping indicator 與 before/after 比較；避免誤將螢幕色彩或縮圖直方圖當成原始 RAW 統計。
- 所有手勢的 commit/cancel、觸控座標、旋轉與遮罩投影有測試；既有 Android 編輯器布局、語系與主題不退化。

### D2 — Drawn masks and repair canvas

- 在既有 `Place masks on photo` 與 native geometry projection 基礎上，擴充直接拖曳 circle/ellipse/gradient，輪廓縮放／旋轉、path nodes、Bézier handles、feather，以及 freehand brush。
- 將手勢映射到原生座標，保留形狀 ID、群組合併語意、參數範圍及 Undo/Redo。針對 crop、rotation、lens correction、orientation 的組合測試投影。
- 完善 spots/retouch 的 source/destination handles 和修復畫布；對原生形狀及 flexi mask 結構未能安全表示的部分保留原始渲染並限制寫入，不能將複雜 mask 強制扁平化。

### D3 — Advanced native controls

- 依 `CONTROL_PARITY.md` 逐項補足：Filmic/AgX 影像取樣、白平衡 spot picker、tone equalizer 圖表、parametric channel histograms、linked liquify strokes、進階選色與原生 mask refinement。
- 先驗證上游真正支援的 native action 和取樣語意；沒有相對應能力時以明確 unavailable 狀態呈現，不提供無效按鈕或寫入 opaque/internal fields。
- 為每項新互動補原生 metadata bounds、pixel comparison、history 與 Compose interaction 測試；依裝置能力控制互動渲染頻率。

**Phase D gate：** 核心修圖功能能以觸控操作且保持桌面版原生語意，不要求逐像素複製 GTK 介面。以相同 fixture 比對手勢／數值輸入造成的原生狀態、預覽及輸出，保留已知功能對等清單。

## Phase E — Android GPU Acceleration

### E1 — Capability discovery and safe fallback

- 確認目前 Android build 的 OpenCL 設定、上游 loader、Android linker namespace、實際 vendor runtime 可用性及裝置能力。編譯成功或能列出 OpenCL 平台都不代表能正確執行 pixelpipe。
- 不在產品中封裝來歷不明的 vendor GPU binary，不以 root、修改系統或未授權的 device hack 作為一般使用者前置條件。
- 能在實際支援的裝置上執行原生 GPU kernel，並明確回報 OpenCL availability、實際使用的 backend 與不支援原因。CPU fallback 必須可靠；GPU 初始化／kernel／記憶體失敗不能造成 session 損毀或錯誤輸出。

### E2 — Pixel parity and measured acceleration

- 相同 RAW、history、output settings 比較 CPU 與 GPU 預覽／全解析度輸出，沿用原生容許值及適當數值標準，不以畫面看起來差不多作驗收。
- 量測 GPU 裝置上的 latency、peak memory、耗電／溫度（可取得時）、連續輸出穩定性及 fallback。若硬體不支援或加速不可靠，保留 CPU-only 作正式支援路徑。

**Phase E gate：** 只有在實際 GPU 執行、像素對等及效能證據齊備時，才將 GPU acceleration 標為支援；GPU 不可成為核心編輯器啟動的必要條件。不得以 Vulkan 或其他自行重寫影像運算取代原始 OpenCL 路徑，除非另行提出獨立架構提案與核准。

## Phase F — RAW Coverage, Optional Codecs & Lens Calibration

### F1 — Camera RAW and export regression matrix

- 建立可追蹤來源與授權的 fixture matrix：GoPro GPR、一般 DNG（不同 compression/bit depth）、代表性 Bayer/X-Trans RAW、CR3、其他已有解碼路徑；依 decoder 現況選定代表性相機，而非宣稱每台相機皆通過。
- 每個樣本記錄解碼路徑、EXIF/orientation、白平衡、RAW black/white、預覽、編輯、輸出尺寸、精度、ICC 及 metadata 需求。以 host 與 ARM64 實際執行區分「編譯」「可開啟」「可編輯」「可全解析度輸出」「桌面對等」。
- 強化 JPEG、PNG、TIFF、XCF 等現有路徑的錯誤與精度驗證；尤其不要將既有較小 XCF fixture 成功直接推論為全解析度 XCF 已驗證。

### F2 — Optional rendered image codecs

- 建議依手機實用性與上游支援狀況分獨立 PR：HEIF/HEIC 與 WebP → AVIF → JPEG XL → OpenEXR/JPEG 2000 等。實際順序以依賴成熟度、授權、APK 體積及使用需求決定。
- 只採原始 darktable 的 codec 路徑、鎖定依賴與可重現建置。各 codec 分別驗證 decode/encode、bit depth、色彩 profile、metadata、quality/lossless 等真正支援的設定、失敗處理、裝置執行與最終 APK runtime closure。
- 不把 DNG 內部壓縮支援混同 rendered JPEG XL 支援；不將只支援 decode 的函式庫宣稱可輸出該格式。維持原生格式能力驅動的 UI。

### F3 — Lensfun and GoPro-specific calibration

- 保留現有 Lensfun 選擇與模式能力檢查；優先驗證 HERO10/HERO11 的實際 RAW 鏡頭校正結果。
- 對 HERO12 Black，先查核可依法使用、來源可靠且對應 RAW shooting mode 的校正資料，並驗證失真／暗角／色差分別支援哪些能力。若無資料，保持明確 unsupported 狀態，不可套用其他型號的校正或生成假參數。
- 相機型號、鏡頭、拍攝模式與 EXIF 對應須有可重現測試。資料庫更新應獨立審查並確認 desktop/Android 讀取一致。

**Phase F gate：** 每個新增支援項目都有 format/camera-specific tests，並至少有對應裝置執行證據；未驗證的壓縮、位深、相機模式不得被隱藏在「全格式支援」的宣稱中。

## Phase G — Photo Workflow and Desktop Feature Parity

### G1 — Module instances, presets and styles

- 完成既有多實例的 copy/delete/reorder/rename 等適用操作與原生 pipeline ordering constraints，保留獨立 history、mask references 及 Undo/Redo。
- 支援官方 presets/styles 的瀏覽、套用與匯入／匯出（依上游實際支援範圍）；驗證色彩空間、相機相關 preset 與版本相容性，不以相似名稱套用錯誤模組。
- 保持內部診斷模組及不可寫入的參數不被直接暴露；同時保留從桌面匯入的未知歷史內容。

### G2 — Multi-image and batch workflow (optional expansion)

- 在單張 RAW 編輯器已達可靠 Beta 後，再評估相片列表／縮圖、相片選擇、評等與標籤、篩選、批次套用 style、批次輸出、job queue、取消與失敗恢復。
- 使用原生 library/database/thumbnail/cache 能力與 Android SAF 權限模型；避免無意義地掃描全部儲存空間或複製完整大型相片庫。
- 相片管理、桌面 lighttable、進階 tethering、列印、Lua 擴充等是否全面移植，需另行確認產品範圍；不是單張編輯器 Beta 的必要前置。

**Phase G gate：** 批次及多實例操作具獨立原生身份、明確進度、取消、部分失敗處理及可復原結果；任何批次操作不得破壞未選取的圖片或其歷史。

## Phase H — Release Readiness & Continuous Upstream Integration

這個階段的維護工作從現在就持續，但 Beta/stable 標籤需達成以下門檻。

### H1 — Release qualification

| 里程碑（建議） | 最低驗收門檻 |
|---|---|
| Alpha — current | 可建立並發布原生引擎 APK；功能／裝置限制公開；不得宣稱可取代桌面版 |
| Alpha verified | Phase A 通過；至少一台真機端到端完成 RAW 修圖與匯出；無已知 P0 資料安全問題 |
| Single-image Beta | Phase A、B、C 通過；Phase D1 與選定核心 D2/D3 功能可用；核心 RAW/輸出有裝置測試；有已知限制與恢復機制 |
| Stable single-image editor | Beta 回歸、使用者操作穩定性、升級／資料遷移、裝置矩陣、長時間操作、簽章／發布與授權稽核均達成明確門檻；無未解決的 P0 缺陷 |
| Expanded desktop parity | Phase D–G 選定範圍達成；逐項 parity matrix 有實際驗證，而非單一百分比 |

- 保留 signed `dev-latest` 自動發布與 artifact 驗證；正式發布前另確認 stable release workflow 是否同樣打包真實引擎。不得將 dependency-only 版本誤當正式可編輯產品。
- 建立 release notes、known issues、裝置需求、原檔保護說明、隱私、GPL 與第三方依賴授權／來源義務稽核。簽章與升級相容性須有驗證。
- 若只有單一裝置可用，清楚標註驗證覆蓋範圍，不能宣稱全面支援所有 Android 手機。

### H2 — Upstream maintenance (continuous)

- 在獨立分支／PR 依 `UPSTREAM_INTEGRATION.md` 更新官方 darktable。先比較 lock revision 到新 revision 的內部 API、parameter introspection、submodules、pixelpipe、history、sidecars、mask 結構、runtime assets 與 plugin targets。
- 使用現有 candidate lock 工具與精確 patch context，審查每個變更，移除被上游解決的 patch。不能手動繞過 compatibility gate。
- 驗證原始 desktop build、host Release/Debug、原生像素 regression、source assembly、ARM64 native build、signed APK packaging、裝置端核心流程。保留原先的可重現基準以供 regression bisect。
- 更新新上游 revision 的 `CONTROL_PARITY.md`、`FORMAT_PARITY.md` 與測試紀錄；不隨意複製舊數字到新的 revision。

## 3. 每個 PR 的共同驗收契約

依變更範圍執行既有測試（實際指令先核對 repo 中現行 workflow 與文件）：

| 測試層級 | 要求 |
|---|---|
| Git/source isolation | `git diff --check`、官方原始碼無未授權變動、lock/patch/submodule 檢查 |
| Desktop/host | 適用的 upstream/desktop build、mobile host API、original-engine Debug/Release regression、RAW fixtures、像素／history／export regression |
| Android JVM | 適用的 Gradle unit tests、Lint、Compose/UI component tests；不靠跳過失敗換取綠燈 |
| Android native/packaging | ARM64 engine build、stage/verifier、runtime hash、APK signature、ABI/16 KiB alignment |
| Android execution | 變更影響的真實 JNI/Instrumentation/UI 流程；必須標註 real device / emulator、特殊執行模式與未驗證部分 |
| Data safety | 原檔 hash、錯誤與取消、輸出目的地安全、session/history 完整性、適用的 XMP round-trip |

可重用目前的 CI workflows；若某項因網路、Maven mirror HTTP 403、裝置或 runner 限制而不能執行，提供原始錯誤、確切指令、受影響範圍及後續驗收步驟，不得把 `NOT RUN` 當成 `PASS`。修正之前要先確認舊有阻礙是否仍存在。

### PR 最終交付報告格式

```text
Phase / PR:
Base commit / Head commit:
Upstream revision:
Scope implemented:
Files and architectural decisions:
Source isolation / upstream diff:
Test command | exact result | PASS / FAIL / BLOCKED / NOT RUN / N/A:
Device / API / ABI / page size / emulator mode (if applicable):
APK variant / SHA-256 / signing verification (if applicable):
Fixture source / SHA-256 / output dimensions and pixel evidence (if applicable):
Known limitations and regressions:
Phase gate: PASS / CONDITIONAL / BLOCKED / FAIL
Next action:
```

「CONDITIONAL」只代表可審查的局部成果，不代表通過該 Phase gate。每個測試的 status 要忠實反映實際執行結果，N/A 須說明原因。報告不得包含簽章金鑰或私人相片。

## 4. 原始 A1 任務範本（歷史紀錄）

下列範本保留最初的 A1 工作範圍，現行任務見上方進度。

```text
Repository: togekk39/darktable-android
Base branch: master
Task: Phase A1 — Reproducible engine-enabled APK and ARM64 runtime validation

Read this roadmap and all referenced current repository documentation.
Inspect the latest master, existing open PRs, CI/release workflows,
engine staging, and native/Android instrumentation tests before changing code.

Use the existing isolated upstream integration and original darktable pixelpipe.
Do not update the upstream revision, reimplement image algorithms, add codecs,
redesign the UI, or attempt later roadmap phases in this PR.

Deliver the smallest reviewable change needed to make the engine-enabled APK
build and ARM64 smoke/instrumentation validation reproducible. Reuse the existing
tests and extend them only where necessary. Investigate the recorded ARM64
emulator boot failure; distinguish build/package verification, host execution,
Android emulation, and physical-device UI validation.

When execution is possible, run the real RAW open → preview → edit → undo/redo
→ full-resolution export → close/reopen → source SHA-256 preservation flow.
Verify the staged native/runtime bytes, APK signature and 16 KiB alignment.
Run relevant existing desktop/host, Android JVM/lint, and staging regressions.
Do not weaken tests or bypass upstream compatibility or runtime checks.

If no usable ARM64 device/emulator exists, provide a reproducible device test
procedure, exact error logs, and mark Android execution BLOCKED or NOT RUN.
Never claim that an unexecuted test passed or that Phase A2 is complete.

Open a reviewable PR against master only for Phase A1 (if repository write
permissions and the current task permit it). Update relevant status docs and
return the roadmap's PR acceptance report, linking test evidence to the exact
commit and APK. Do not merge the PR or start Phase A2 without review.
```

## 5. Scope and planning notes

- Roadmap 的 Phase、優先度、Beta/stable 門檻及 PR 拆分是依目前驗收結果擬定的工程建議，並非專案既定承諾或官方 darktable 發布計畫。
- 建立規劃時以 repository 文件、PR 和 CI 紀錄為依據。後續實機驗收與可重現的效能數據分階段補充。
- 優先建立可用的單張非破壞式 RAW 編輯器，而不是要求完整 GTK／桌面 lighttable、列印、tethering 等功能才能發布。完整桌面工作流程是否納入產品範圍，由後續需求決定。
- 不使用虛構工時、完成百分比或發布日期。依可重現證據、實際測試裝置與開發結果更新 roadmap 狀態。
