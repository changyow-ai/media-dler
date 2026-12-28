# 修正切換雲端音訊格式後的轉錄續跑

## 目前行為

雲端轉錄使用同一個引擎識別。WAV 每段 5 分鐘、M4A 每段 10 分鐘，兩者皆重疊 5 秒。續跑以已完成段數換算起點，因此 WAV 完成首段後切成 M4A 會從 9:55 開始，漏掉 5:00 至 9:55。反向切換則從 4:55 開始，重處理已完成的音訊。此行為依程式碼推導，待實機重現。 [雲端分段](../app/src/main/java/com/changyow/mediadler/transcribe/CloudTranscriptionEngine.kt#L56) · [續跑判定](../app/src/main/java/com/changyow/mediadler/transcribe/TranscriptionManager.kt#L135) · [分段起點](../core/src/main/kotlin/com/changyow/mediadler/core/transcribe/WindowPlanner.kt#L47)

## 預期行為

雲端檢查點保存實際使用的分段設定。設定相符時沿用進度，設定不同或舊紀錄無法確認時從頭轉錄。 [TranscriptionService.kt](../app/src/main/java/com/changyow/mediadler/transcribe/TranscriptionService.kt#L188)

## 驗收條件

- 用同一份約 12 分鐘的音檔，於 1:00、5:30 和 9:00 各錄一句容易辨識、只出現一次的口語標記。分別以 WAV 和 M4A 開始轉錄，讓首段成功並保存檢查點，再讓第二段請求失敗。切換音訊格式後重新分享同一個檔案以續跑。兩種切換方向都應從 0:00 重新轉錄，最後逐字稿包含三句標記，各一次。
- 以相同方式讓第二段失敗，維持原本的音訊格式再重新分享。確認保留首段逐字稿、從下一段開始，且三句標記各出現一次。
