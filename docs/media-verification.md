# 貼文與逐字稿功能驗證

環境為 Android 37、arm64-v8a 的專用手機模擬器，螢幕 1080 × 2400。實機未參與驗收。測試只使用合成內容與公開範例，沒有上傳私人備份。建置時需包含 [sherpa-onnx 原生程式庫](../scripts/fetch-sherpa-libs.sh)。主機執行 47 項核心測試與 25 項 App 測試，均通過，包括 4 項實際 FFmpeg 測試。

功能操作與錄音矩陣以 Debug 版驗證。另於 Release 版（arm64-v8a，SHA-256 開頭 `1c0b27fe`）斷網重測，五項 R8 檢查均通過，涵蓋中文 OCR、內建 yt-dlp 與 FFmpeg、E5 推論與索引、佇列資料重開及協程切換與取消。

## 轉錄

用 [測試素材製作程式](../scripts/make-short-videos.py) 產生影片，以預設裝置端 SenseVoice Small INT8（2024-07-17）、自動偵測語言及 sherpa-onnx 1.13.2 跑 [Android 完整流程](../app/src/androidTest/java/com/changyow/mediadler/transcribe/ShortAudioDeviceTest.kt)。每次建立新檔案，先確認工作和儲存紀錄皆不存在，再排入前景服務。最後從儲存區讀回結果，核對文字、段落與狀態。

| 情境 | 影片數 | 每部次數 | 觀察 |
|---|---:|---:|---|
| 1.75 秒單句、9 秒片尾才開口、音量 1%、8 秒英文 WebM | 4 | 3 | 12 次都產生文字 |
| 2 秒裁切、6 秒中文、24 秒首句後靜音、8 秒中英混合、背景旋律 | 5 | 1 | 5 次都產生文字 |
| 公園與海邊各 15 秒、首音軌延遲約 5 秒、68 秒跨窗教學 | 4 | 1 | 4 次都產生文字 |
| 純靜音、無音軌 | 2 | 1 | 分別提示靜音及無可讀音軌，輸入仍可重試 |

音訊涵蓋 16、22.05、44.1、48 kHz、單聲道、雙聲道、MP4/AAC 與 WebM/Opus。基準版 `f036876` 另跑 14 部、22 次，20 次有聲非空，2 次對照正確失敗。兩輪共 45 個不同工作識別。尚未重現偶發的人聲空白，也沒有證據顯示它與下列兩個可重現的問題同源。下一次可按[短片診斷流程](short-audio-asr.md)核對音軌、解碼、取樣、推論、合併與儲存。

- 延遲音軌的第一個輸出時間為 4,953,015 微秒。原 PCM 串接忽略前置間隔，第一個明顯人聲樣本落在 62 毫秒。保留原時間軸後，Android 平台解碼為 5,015 毫秒，App 內 FFmpeg 為 5,014.94 毫秒，模型回傳的第一段為 4,980–5,940 毫秒。
- 68 秒教學在 60 秒接縫的兩窗各以句號、逗號結尾，純字串比對保留了兩份「記得定期備份你的照片」。現在用重疊時間和語句核對，僅保留一次，時間為 57.480–61.320 秒。另在第一個分窗停止，再於同一程序接續辨識，12 段文字、時間及順序和不中斷的結果相符。重新載入匯出的原文 WebVTT，在 0.060、57.480、63.360 秒起播，三段字幕和播放時間吻合，跨窗句從 0:57 播至 1:00。

### 實際逐字稿節錄

基準版以原始格式器重播 Android 辨識結果。68 秒教學尾段原本逐句換行，並在接縫重複一句。

```text
最後一個步驟很重要。
記得定期備份你的照片。
記得定期備份你的照片，避免資料遺失。
今天的介紹就到這裏，謝謝大家。
```

整理後全文分四段，以下是最後一段。

> 最後一個步驟很重要。記得定期備份你的照片，避免資料遺失。今天的介紹就到這裏，謝謝大家。

中英混合範例原本在 Python 中間換行。

```text
這次請先打開你的電腦，op the browser and search for P
ython。
```

整理後保留同一句，也保留原本的辨識用詞。

> 這次請先打開你的電腦，op the browser and search for Python。

離線重測時，正常音量的對照組正確辨識「開放時間」。裁至兩秒、加入背景音和音量降至 1% 的樣本都辨識成「開飯時間」，低音量三次結果相同。「Open」仍辨識為「op」，「外接硬碟」仍辨識為「外界硬碟」。跨窗的「定期備份」僅出現一次，後面的「避免資料遺失」也保留。完成率無法代表辨識準確率。

### 時間碼和影片

| 來源 | 可用時間 |
|---|---|
| WebVTT 字幕 | 使用字幕原始起迄及原文。連續捲動字幕的重複行只從閱讀稿排除。 |
| SenseVoice 和其他 sherpa-onnx 引擎 | 有可對齊的詞元時間才使用。SenseVoice 已用影片測試，詞元時間與精確音素邊界可能有差距。 |
| Whisper.cpp | 使用原生分段時間。此輪驗證 JNI 建置，未下載所有語音模型逐一重跑。 |
| 雲端辨識 | 只有供應商回傳可對齊的真實時間才可跳轉。以測試服務核對，未上傳音訊。 |
| 舊版純文字或無可讀影片 | 可看摘要，沒有可信時間及可播放檔案時隱藏播放操作。 |

主機以 App 的 `videoHighlights` 與 `ApiClient.generateText` 執行兩次 OpenAI Responses 請求。輸入內容為公園與海邊測試短片使用的兩組合成腳本，僅含段落編號及原文。GPT-6 Luna 低推理共用 312 個輸入與 312 個輸出 token，無快取，按[標準費率](https://developers.openai.com/api/docs/pricing)估約 0.0001872 美元。兩次各有三個重點，第二段分別為「花園裡有三朵玫瑰」和「沙灘上有一隻螃蟹」，App 對應至第 5 秒。

模擬器另以固定回應穩定重現點擊，不在裝置保存測試金鑰。[播放器測試](../app/src/androidTest/java/com/changyow/mediadler/ui/transcribe/VideoHighlightsPlaybackTest.kt)分別點兩部影片的開頭、中段與末段。六次的時間皆由 0、5、10 秒前進到 1、6、11 秒，逐項對照字幕與綠色或藍色畫面，複製和分享送出的文字一致。測試依賴字幕、畫面和播放器時鐘，未以聽感判定。

## 分享與暫存

[分享入口測試](../app/src/androidTest/java/com/changyow/mediadler/PostTrackingTest.kt)以受控貼文擷取器實際啟動外部分享，核對未啟用、讀取失敗、同篇兩次、重建畫面、內部預覽及原文連結。可從清單開啟既有備份。前景測試將暫存設在接近期限，到期時列項消失，正式備份仍可讀。另以[可控台北時間及 DataStore](../app/src/test/java/com/changyow/mediadler/data/post/PostTrackingStoreTest.kt)驗證午夜換日、24 小時、3 天、一週、續期及到期重開。

## 搜尋

[圖片與影片測試](../app/src/androidTest/java/com/changyow/mediadler/data/post/PostMediaIndexTest.kt)用 App 內檔案與 FileProvider 提供的外部內嵌 Markdown，兩者都以隨附的中文 OCR 找到「圖片 2 · 自由旅行」。畫面可開第二張圖。刪圖、換圖、補件、重新掃描及移除後已比對結果，外部測試未涵蓋實體 SD 卡或特定雲端硬碟。

同一篇的第一部影片以舊文字稿命中「瀑布步道」，沒有時間。第二部以附件辨識命中「圓山茶館」，真實欄位值為 2,350 毫秒。另一組畫面測試從「螃蟹」開啟第二部影片，實際播放位置 0:05。不同 URI 指向同一檔案的情境已驗證。未完成的工作及無法確定影片的共用貼文網址不命中。這組測試以指定逐字稿內容驗證關聯，搜尋本身不啟動辨識。

[影片流程測試](../app/src/androidTest/java/com/changyow/mediadler/ui/transcribe/VideoTranscriptFlowTest.kt)在同一份備份點選兩部影片。影片 1 沿用原本逐字稿，影片 2 取消後沒有新工作，確認後以 SenseVoice 實際產生三段，開始時間為 60、5,040、10,020 毫秒。從轉錄記錄重開並匯出 WebVTT，測試攔截系統選檔回傳測試目的地，再從輸出檔逐段比對時間與原文。

### 離線語意搜尋

模擬器離線時，兩篇測試備份中輸入「自架相簿」，僅出現「自架相簿實作筆記」。按下鍵盤搜尋鍵後，中文結果保留，下面追加英文段落 How to self-host Google Photos alternatives。改成不會命中的詞後畫面不再顯示舊結果，清空時恢復兩篇。另以[增量索引測試](../app/src/androidTest/java/com/changyow/mediadler/ui/post/SemanticSearchTest.kt)確認不同版本、長文切段、排除使用者備註、掃描不完整時保留向量。

在已安裝模型的 Android 37 ARM64 模擬器關閉網路，以 `evaluateE5=true` 執行[裝置端排名測試](../app/src/androidTest/java/com/changyow/mediadler/data/semantic/EmbeddingEvaluationTest.kt)。每輪重建索引，固定組有 12 段、留出組 30 段，另以未參與調整的 24 段測 8 題。下表比較基準版與目前版本的目標名次。三輪的第一名和名次均相同。

| 組別 | 查詢 | 基準名次 | 目前名次 | 目前第一名 |
|---|---|---:|---:|---|
| 固定 | 京都賞楓 | 1 | 1 | 京都の紅葉おすすめスポット |
| 固定 | 自架相簿 | 2 | 1 | How to self-host Google Photos alternatives |
| 固定 | 減肥 | 1 | 1 | 체지방을 줄이는 효과적인 방법 |
| 固定 | passive income | 1 | 1 | 分享我每月領股息的投資方式 |
| 留出 | 如何做酸種麵包 | 4 | 2 | How to bake banana muffins |
| 留出 | 巴黎地鐵票價 | 1 | 1 | Combien coûte un trajet en métro à Paris ? |
| 留出 | 遺失護照 | 1 | 1 | Qué hacer si pierdes tu pasaporte en el extranjero |
| 留出 | 貓咪生病 | 1 | 1 | Dấu hiệu mèo bị ốm cần đi bác sĩ thú y |
| 留出 | 修理腳踏車煞車 | 4 | 2 | バイクのエンジンの点検 |
| 留出 | vegetarian restaurants | 2 | 2 | 大阪の焼肉食べ放題 |
| 留出 | avoid credit card fraud | 1 | 1 | 防範信用卡盜刷的實用做法 |
| 留出 | office stretching | 1 | 1 | 사무실에서 할 수 있는 스트레칭 |
| 留出 | solar power for homes | 1 | 1 | Wie Sie Ihr Haus mit Solarstrom versorgen |
| 留出 | sleeping through the night | 1 | 1 | 改善半夜頻繁醒來的睡眠問題 |
| 獨立 | 如何清理咖啡機 | 1 | 2 | Grinding coffee beans at home |
| 獨立 | 取消旅館訂房 | 1 | 1 | ホテルの予約をキャンセルする方法 |
| 獨立 | 手機電池更換 | 1 | 1 | Remplacer la batterie de votre smartphone |
| 獨立 | 防止番茄裂果 | 2 | 1 | How to keep tomatoes from splitting |
| 獨立 | train station lockers | 1 | 1 | 車站的行李寄物櫃使用指南 |
| 獨立 | waterproof hiking boots | 2 | 2 | Waterproof watches for swimming |
| 獨立 | guitar tuning | 6 | 6 | Guitar chord charts |
| 獨立 | recover deleted files | 2 | 2 | Recover a forgotten password |

固定組 4 題的目標均排第一。留出組原本排第一的 7 題維持第一，其餘 3 題排第二。獨立組仍有 4 題第一、7 題在前二名。「如何清理咖啡機」的除垢教學退到第二，「防止番茄裂果」的目標升到第一。

上表列出完整索引的名次。畫面另保留關鍵字命中，最多補 5 筆分數達 0.5 且至少為最高分 95% 的相關段落。套用[畫面篩選條件](../app/src/main/java/com/changyow/mediadler/ui/post/SemanticSearch.kt)後，酸種麵包的目標段落雖排第二，分數 0.522 低於門檻 0.570，不會出現在這組相關結果中。小型樣本無法代表完整私人收藏的命中率。

- 使用 [E5 Small 量化模型與 SentencePiece 分詞資料](https://huggingface.co/Xenova/multilingual-e5-small/tree/761b726dd34fb83930e26aab4e9ac3899aa1fa78)，共 123,377,236 位元組，無 API 費。每段 384 維。相同模型使用相同分段指紋，重查不重算舊段，改一段只新增一次推論。
- 固定組的 SQLite 索引大小為 53,248 位元組。三輪載入模型的中位數為 196 毫秒（145–1,285，含首輪冷啟動），首次查詢含建庫中位數為 149 毫秒（140–200）。沿用已載入的模型查詢 12 次，中位數為 13.5 毫秒（6–17），不含載入與 UI。實際搜尋會開啟模型，查完釋放推論工作階段。
- 模擬器測試程序的 PSS 起初為 108,705 KiB，三輪開啟期間抽樣 274,724–276,442 KiB，關閉後 159,838–162,752 KiB。實機尖峰記憶體未測量。
- 另一台相同 API 等級的 Release 模擬器首次執行[語意搜尋測試](../app/src/androidTest/java/com/changyow/mediadler/data/ytdlp/R8RuntimeSmokeTest.kt)，從公開來源下載並驗證模型，輸入「京都賞楓」時日文賞楓貼文排在賞櫻貼文之前。這次測試連同首次下載耗時 155.084 秒。
- 目前採用 Multilingual E5 Small。OpenRouter 的雲端向量測試暫停，沒有 Qwen3 Embedding 8B 的服務端排名、裝置耗用或實際帳單可供比較。OpenAI 摘要的用量不計入搜尋。
