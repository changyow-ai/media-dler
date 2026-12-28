# 改善 SenseVoice 對短片、低音量與中英混語的辨識（P2）

## 目前行為

在 v0.3.7 的 Android 37 ARM64 模擬器用預設 SenseVoice Small INT8 離線轉錄。15 份素材共建立 23 個工作，21 個有聲工作完成，純靜音及無音軌各正確回報失敗一次。完成的逐字稿仍有以下誤聽。

| 素材 | 預期詞句 | 實際辨識 |
| --- | --- | --- |
| `clean.mp4` 原音對照 | 開放時間 | 開放時間 |
| `cropped.mp4` 裁至兩秒 | 開放時間 | 開飯時間 |
| `quiet.mp4` 音量降至原本的 1% | 開放時間 | 三次均為「開飯時間」 |
| `music.mp4` 有背景音 | 開放時間 | 開飯時間 |
| `mixed.mp4` 中英混語 | Open the browser | op the browser |
| `window.mp4` 教學影片 | 外接硬碟 | 外界硬碟 |

## 重現方式

1. 在沒有轉錄工作的測試環境，使用[短片產生程式](../scripts/make-short-videos.py)準備完整 15 份素材，將檔案放入測試 App 的 `cache/asr-fixtures`。
2. 備妥預設模型，選擇自動偵測語言並關閉網路。以 `shortAudio=true` 執行[短片轉錄測試](../app/src/androidTest/java/com/changyow/mediadler/transcribe/ShortAudioDeviceTest.kt)，逐筆核對新工作的逐字稿與原音。

## 預期行為

裁切、音量改變或加入背景音後仍能辨識「開放時間」。中英切換時保留完整的英文動詞，教學影片正確辨識硬碟名稱。

## 驗收條件

- 固定同一批素材與語言設定，每次建立新工作。逐筆比對表列詞句，忽略英文大小寫及標點，低音量重跑三次均須正確。
- 確認正常音量對照仍正確，跨段的「定期備份」只出現一次且保留「避免資料遺失」。純靜音和無音軌仍應分別回報失敗。
- 另用未參與調整的短片比對調整前後的誤聽與漏字。此項追蹤預設模型的逐字稿品質，替代模型研究見[議題 05](05-evaluate-small-offline-asr-models.md)。
