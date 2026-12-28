# 評估替換小型／微型離線語音辨識模型

查核日期 2026-12-09。目標是改善 Android 裝置端的台灣華語、英文與句內中英混語轉錄。這次比較以小型下載約 200 MB 以內、微型約 60 MB 以內為範圍。下載量、解壓後儲存與推論峰值記憶體分開看。

## 目前行為

預設為 SenseVoice Small INT8，使用 2024-07-17 版約 163 MB 的壓縮包。App 使用 sherpa-onnx v1.13.2，在 CPU 上以 1–2 執行緒轉錄。既有的 Fun-ASR-Nano INT8 和 Qwen3-ASR 0.6B INT8 分別約 842 MB 和 879 MB。 [目前的模型選項](../core/src/main/kotlin/com/changyow/mediadler/core/model/Settings.kt#L50) · [下載大小](../app/src/main/java/com/changyow/mediadler/transcribe/SherpaModel.kt#L27) · [推論設定](../app/src/main/java/com/changyow/mediadler/transcribe/SherpaRecognizerConfig.kt#L14) · [原生引擎版本](../scripts/fetch-sherpa-libs.sh#L13)

## 研究結果

| 優先比較 | 下載與部署 | 適用性 |
| --- | --- | --- |
| **小型 X-ASR zh-en offline punct INT8** | 2026-06-03 封裝，約 136 MB，模型約 160M 參數。Zipformer transducer，封裝含 encoder、decoder、joiner 和 tokens。權重模型卡標示 Apache-2.0。 | 支援華語與英文，上游離線示例能輸出句內中英混語和標點。App 目前的原生版本有整數張量相容性差異。 [官方部署](https://k2-fsa.github.io/sherpa/onnx/x-asr/index.html#non-streaming-models) · [權重模型卡](https://huggingface.co/GilgameshWind/X-ASR-zh-en) |
| **微型 Tiny Malaysian STT Transducer v7 INT8** | 2026-12-06 更新，所需 ONNX 與 tokens 約 50 MB。Zipformer transducer，Apache-2.0。原始 v7 固定 revision `b1e20cba2152132926429abf10bc953cc9f05903` 的四個離線檔在根目錄。 | 支援馬來語、英文、華語、泰米爾語及混語。上游以馬來西亞語料為主，建議先用 v7 比較常見英文術語與台灣華語，再決定是否提供微型選項。 [模型卡與版本紀錄](https://huggingface.co/Scicom-intl/Tiny-Malaysian-STT-Transducer) · [固定版本檔案](https://huggingface.co/Scicom-intl/Tiny-Malaysian-STT-Transducer/tree/b1e20cba2152132926429abf10bc953cc9f05903) |
| Tiny Malaysian STT CTC INT8 | 發行方列約 42 MB，Apache-2.0，使用同系列 Zipformer encoder 加 CTC。 | 上游模型卡列出 v6 的馬來西亞基準 WER 為 14.0%（CTC）與 9.6%（Transducer）。先測約 50 MB 的 Transducer，CTC 可在記憶體或速度有實際需求時再比較。 [CTC 模型卡](https://huggingface.co/Scicom-intl/Tiny-Malaysian-STT-CTC#results) · [Transducer 模型卡](https://huggingface.co/Scicom-intl/Tiny-Malaysian-STT-Transducer#results) |

- **有比 SenseVoice 強的公開成績嗎？** X-ASR 作者在同一比較表報告，LibriSpeech clean／other 的 WER 為 2.56%／5.56%，SenseVoice Small 為 3.16%／7.21%。WenetSpeech net／meeting 的 CER 則為 5.83%／7.06% 對 5.73%／6.47%，SenseVoice 較低。表格未確認使用這次要部署的 INT8 封裝，也缺少台灣華語、中英混語與 Android 同機比較，現階段不足以決定替換預設。 [作者的公開基準比較](https://huggingface.co/GilgameshWind/X-ASR-zh-en#public-benchmark-model-comparison)
- **近期微型模型的證據。** Tiny Malaysian 論文於 2026-12-01 提交，主分析與模型卡的新權重有不同版本。模型卡列 v6 與 v7 的整段馬來西亞基準 WER 均為 9.6%，並指出 v7 在程式術語較好，部分電話編碼測試略退。作者的 v6 FLEURS 英文 WER 為 18.7%、華語 CER 為 17.7%，該表沒有 SenseVoice 同場分數。 [論文](https://arxiv.org/abs/2612.02114) · [版本及評測](https://huggingface.co/Scicom-intl/Tiny-Malaysian-STT-Transducer#accuracy-progress)
- **其他篩選結果。** Moonshine Mandarin Tiny Streaming 為 34M 參數、MIT，有 Android SDK，但華語與英文是各自的模型。Whistle 約 16.9 MB，語言表沒有華語。FireRedASR2 CTC 支援中英，單一 INT8 權重已約 740 MB。這三項未列入同一輪的雙語小模型比較。 [Moonshine 模型表](https://github.com/moonshine-ai/moonshine/blob/main/docs/models/available-models.md) · [Moonshine Android 範例](https://github.com/moonshine-ai/moonshine/releases/tag/v0.1.6) · [Whistle 官方語言表](https://cactuscompute.com/blog/whistle) · [FireRedASR2 CTC 封裝](https://k2-fsa.github.io/sherpa/onnx/FireRedAsr/pretrained.html)

## App 修改範圍

1. 先以固定 revision 的 **Tiny Malaysian Transducer v7** 與 SenseVoice 做主機冒煙測試，再加入 **X-ASR offline punct INT8** 做同一語料的比較。沿用 `OfflineRecognizer` 的 transducer 設定與現有模型管理；Tiny 以固定四個檔案組成模型套件，X-ASR 使用上游封裝。啟用下載前記錄精確 bytes、SHA-256、必要檔案及授權。 [現有模型驗證](../app/src/main/java/com/changyow/mediadler/transcribe/SherpaModelManager.kt#L54) · [Kotlin 綁定](../app/src/main/java/com/k2fsa/sherpa/onnx/OfflineRecognizer.kt#L136) · [既有主機驗證工具](../scripts/check-model-catalog.py#L29)
2. **X-ASR 有標點包先以 sherpa-onnx v1.13.3 做相容性驗證。** 上游匯出器使用 int32 的 encoder 長度與 decoder token 輸入，App 的 v1.13.2 使用 int64。v1.13.3 已含對應的型別轉換。Tiny v7 也要在 App 目前的原生版本確認能載入並完成推論。若整合需要升級原生引擎，SenseVoice 基準也用相同版本重測。 [X-ASR 匯出器](https://github.com/k2-fsa/sherpa-onnx/blob/master/scripts/zipformer-transducer/x-asr/export-non-streaming.sh) · [v1.13.2 transducer](https://github.com/k2-fsa/sherpa-onnx/blob/v1.13.2/sherpa-onnx/csrc/offline-transducer-model.cc#L103) · [上游修正](https://github.com/k2-fsa/sherpa-onnx/pull/3656) · [v1.13.3 型別轉換](https://github.com/k2-fsa/sherpa-onnx/blob/v1.13.3/sherpa-onnx/csrc/offline-transducer-model.cc#L128)
3. 先沿用既有離線音訊管線。Tiny 模型卡建議單次推論約 30 秒內，沿用 App 的內部分段能力與既有 60 秒續跑座標。針對候選模型確認正體字轉換，依輸出中文字判斷是否轉字，並保留句內英文。現有 sherpa 模型間共用續跑識別，模型比較各自建立新任務，避免同份結果混入前一個模型的文字。 [現有分段及續跑](../app/src/main/java/com/changyow/mediadler/transcribe/SherpaOnnxEngine.kt#L116) · [現有續跑識別](../app/src/main/java/com/changyow/mediadler/transcribe/SherpaOnnxEngine.kt#L38) · [正體字轉換](../app/src/main/java/com/changyow/mediadler/transcribe/OpenCcConverter.kt#L12) · [Tiny 離線用法](https://huggingface.co/Scicom-intl/Tiny-Malaysian-STT-Transducer#use)

## 驗收條件

- 在同一台 ARM64 Android 裝置，固定 PCM、執行緒數、語言模式與評分正規化，對照 SenseVoice。使用同一份有人工對稿的台灣華語、英文與自然句內混語，包含本地人名、英文術語、1–3 秒短片、噪音、靜音與跨分段長檔。記錄華語 CER、英文 WER、混語 MER，另檢查尾字、幻覺和標點。 [既有評估規格](../docs/asr-model-catalog.md#證據強度)
- 記錄實際下載與解壓大小、峰值 PSS、轉錄耗時與失敗數。下載完成後切飛航模式，從正常分享入口完成轉錄，檢查正體字、續跑接縫與手動切回 SenseVoice。
- 混語 MER 低於 SenseVoice，華語 CER 與英文 WER 無明顯退步，且手機耗時與記憶體可接受時，再評估換預設。保留已有的模型選擇及下載；成績只支持特定用途時，在該用途下評估提供為可選模型。

## 離線發言者分段

發言者分段（speaker diarization）為同一段錄音產生「發言者 1、發言者 2」等匿名標籤和起訖時間。逐字稿需要將這些區間與語音辨識的文字時間對齊。sherpa-onnx 已提供本機的分段、聲紋特徵與分群流程，以及 ARM64 Android 示範。 [分段 API](https://k2-fsa.github.io/sherpa/onnx/c-api/html/speaker_diarization.html) · [Android 示範](https://k2-fsa.github.io/sherpa/onnx/speaker-diarization/apk.html)

| 候選 | 分段權重大小 | 適用性 |
| --- | --- | --- |
| **首測 pyannote segmentation-3.0 INT8 + 3D-Speaker CAM++ 中英版** | pyannote 約 1.5 MB，CAM++ 官方 ONNX 約 27 MB，合計約 30 MB。搭配約 50 MB 的 Tiny Malaysian STT，兩段流程的權重合計約 80 MB。 | 沿用 App 已有的 sherpa-onnx。pyannote 權重為 MIT，CAM++ 中英權重上游模型卡標示 Apache-2.0。官方 Android 示範使用同一套分段 API 搭配 3D-Speaker 的 ERes2Net；這個 CAM++ 組合仍需在本 App 的原生版本跑過。 [分段權重](https://huggingface.co/csukuangfj/sherpa-onnx-pyannote-segmentation-3-0/tree/main) · [MIT 授權](https://huggingface.co/pyannote/segmentation-3.0/blob/main/LICENSE) · [sherpa-onnx 聲紋權重](https://github.com/k2-fsa/sherpa-onnx/releases/expanded_assets/speaker-recongition-models) · [CAM++ 授權及來源](https://huggingface.co/echo-hello/speech_campplus_sv_zh_en_16k-common_advanced-onnx) |
| **微型方案 pyannote INT8 + CAM++ 中英 INT8** | pyannote 約 1.5 MB，社群版 CAM++ INT8 檔案約 8.6 MB，合計約 10 MB。搭配 Tiny Malaysian STT 約 60 MB。 | 量化版聲紋模型先與官方 CAM++ ONNX 版做同機比較，檢查換人時機和同一位發言者被分成多人的情形。 [社群轉換紀錄](https://huggingface.co/Luigi/campplus-zh-en-onnx) · [實際檔案大小](https://huggingface.co/Luigi/campplus-zh-en-onnx/tree/main) |
| Moonshine 的 pyannote Community-1 | 兩個分段模型合計 8.2 MB，另有 Moonshine Android 執行元件。 | Android SDK 的轉錄器可下載權重後離線使用發言者標籤。模型來自 CC BY 4.0 的 Community-1。 [Moonshine 部署文件](https://github.com/moonshine-ai/moonshine/blob/main/docs/diarization-models.md) · [上游模型卡](https://huggingface.co/pyannote/speaker-diarization-community-1) |

### App 修改與驗收

- 本機四種 ABI 的 `libsherpa-onnx-jni.so` 均查到 `OfflineSpeakerDiarization` 的 7 個 JNI 匯出。先用獨立短檔測試確認能回傳匿名區間。接入 App 時，選用含上游短尾終止修正的原生建置及對應 Kotlin 綁定，並測試靜音與短尾。上游目前的進度回呼無法中止該次原生處理。 [v1.13.2 JNI](https://github.com/k2-fsa/sherpa-onnx/blob/v1.13.2/sherpa-onnx/jni/offline-speaker-diarization.cc) · [已合併的短尾修正](https://github.com/k2-fsa/sherpa-onnx/pull/4289) · [中止限制](https://github.com/k2-fsa/sherpa-onnx/issues/4269)
- 先用既有 SenseVoice 的 token 時間點對齊發言者區間。現有流程只取回辨識文字，需把時間點換算到來源音軌的位置，並讓轉錄記錄保存發言者標籤。重疊或歸屬不明的片段可標示「重疊」或「未辨識」，保留文字。v1.13.2 JNI 接收整段浮點 PCM，16 kHz 單聲道一小時光 PCM 就約 230 MB。長檔若需分批，確認跨批次的同一發言者沿用同一標籤。 [SenseVoice 時間點](https://github.com/k2-fsa/sherpa-onnx/blob/v1.13.2/sherpa-onnx/csrc/offline-recognizer-sense-voice-impl.h#L23-L48) · [現有文字合併](../app/src/main/java/com/changyow/mediadler/transcribe/SherpaOnnxEngine.kt#L136) · [轉錄記錄](../app/src/main/java/com/changyow/mediadler/transcribe/TranscriptJob.kt#L14)
- 在同一台 ARM64 Android 手機開啟飛航模式，用有人工標註的台灣華語雙人訪談、三人中英混語及含插話的錄音，比較兩個 CAM++ 版本。確認同一位發言者再次開口時沿用同一標籤、單人語音維持一個標籤、複製與重開後標籤一致。記錄發言者分段錯誤率（DER）、總耗時和峰值 PSS，再決定是否採用約 10 MB 的版本。

本次查核涵蓋上游模型卡、發布紀錄、論文、App 原始碼與本機 JNI 匯出。研究階段未執行模型推論，Android 成績待實測。
