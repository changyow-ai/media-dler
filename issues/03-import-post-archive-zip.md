# 匯入單篇貼文備份 ZIP

## 目前行為

含影片的貼文可從閱讀器匯出 ZIP。ZIP 內有 `post.md` 和 `media/` 下的影片，圖片內嵌在 Markdown。換機後要先手動解壓縮，再在貼文備份選擇資料夾，才能讓 App 掃描 Markdown。 [閱讀器匯出](../app/src/main/java/com/changyow/mediadler/PostMarkdownActivity.kt#L129) · [ZIP 格式](../app/src/main/java/com/changyow/mediadler/data/post/PostArchiveStore.kt#L132) · [資料夾掃描](../app/src/main/java/com/changyow/mediadler/data/post/PostArchiveLibrary.kt#L55)

## 預期行為

- 在「貼文備份」加入「匯入 ZIP」，用系統檔案選擇器選取一份由閱讀器「匯出 ZIP」產生的單篇備份。
- 匯入後在清單新增一筆貼文，可用既有閱讀器離線查看正文、備註、內嵌圖片和影片；來源連結也要保留。
- ZIP 無法讀取、缺少 Markdown 或缺少 Markdown 引用的影片時，顯示失敗原因，清單不新增紀錄。

## 驗收條件

- 用原裝置匯出一篇含正文、備註、圖片和影片的貼文，將 ZIP 放到乾淨安裝的測試裝置可讀取的位置。
- 開啟飛航模式，在「貼文備份」選取 ZIP。確認清單出現一筆新紀錄，正文與備註正確、圖片可開啟、影片可播放、來源網址一致。
- 移走原 ZIP 並重開 App 後，再確認可從清單離線閱讀及播放影片。
- 選取一份刪掉被引用影片的 ZIP，確認畫面提示缺少影片，清單維持原有筆數。

## P2 追蹤｜直接匯入 v0.3.6 無清單的單篇分享包

### 目前行為與重現方式

1. 在 v0.3.6 分享一篇含備註、內嵌圖片及引用文章的貼文。確認 ZIP 內有 `post.md` 與 `article.md`，沒有 `archive.json`。
2. 在 v0.3.7 離線開啟「貼文 → 已儲存 → 匯入貼文 ZIP」，選取這份 ZIP。App 拒絕匯入，原資料未受影響。含清單的 v2 備份已可直接還原，重複匯入同一份會略過。
3. 將實際由 v0.3.6 產生的分享包解壓到空資料夾，透過 Android 系統檔案選擇器（SAF）授權並重新掃描。在 Android 37 離線驗證時，清單出現一篇外部貼文，正文、兩行備註、引用文章及兩張內嵌圖片皆可讀取。

### 預期行為

讓使用者直接選取上述舊分享包還原到 App 內，省去手動解壓和授權資料夾的步驟。現行操作見[離線還原說明](../README.md#下載)。

### 驗收條件

- 用 v0.3.6 實際產出的分享包測試。離線直接匯入後移走 ZIP 並重開 App，核對來源、正文、備註、圖片與文章，另用含影片的舊分享包確認可離線播放。
- 重複選取同一份不新增副本。缺少引用附件或無法辨識為貼文的 ZIP 應提示原因，保留既有資料。
- 確認[含清單的還原流程](../app/src/androidTest/java/com/changyow/mediadler/data/post/PostZipRestoreTest.kt)仍可使用，損壞的清單仍會遭拒。
