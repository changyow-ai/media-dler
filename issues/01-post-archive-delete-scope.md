# 防止貼文備份誤刪一般 Markdown

## 目前行為

貼文備份會把所選資料夾內的 `.md` 檔列入清單。只要資料夾授權寫入且檔案支援刪除，一般筆記也會出現在單筆刪除與全選刪除的範圍內。這個情境由原始碼判讀，待實機重現。 [資料夾掃描](../app/src/main/java/com/changyow/mediadler/data/post/PostArchiveLibrary.kt#L89) · [清單選取](../app/src/main/java/com/changyow/mediadler/ui/post/PostArchiveScreen.kt#L132)

## 預期行為

在掃描時沿用既有的來源欄位辨識 App 產生的貼文備份，涵蓋 v0.2.4 與目前格式。外部 Markdown 只有在辨識為貼文備份後才可選取刪除，執行刪除時再確認檔案符合備份格式。 [刪除流程](../app/src/main/java/com/changyow/mediadler/data/post/PostArchiveLibrary.kt#L133) · [v0.2.4 格式測試](../app/src/test/java/com/changyow/mediadler/data/post/PostArchiveFormatTest.kt#L94)

## 驗收條件

- 在可寫的測試資料夾混放一般 Markdown 筆記、一份 v0.2.4 備份，以及一份目前格式的備份。
- 確認兩份備份都能開啟並加入刪除選取，一般筆記無法透過單筆選單或全選加入刪除。
- 全選並確認刪除後，兩份備份已刪除，一般筆記和內容完整保留。
