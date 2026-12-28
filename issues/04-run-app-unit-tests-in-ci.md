# 在 GitHub Actions 執行 App 單元測試

## 目前行為

GitHub Actions 會跑 HLS 的 Python 測試與 `:core:test`，並建置 Debug APK。貼文格式、Threads 解析和 X／Instagram 解析的單元測試位於 `app`。 [建置流程](../.github/workflows/build.yml#L45) · [貼文單元測試](../app/src/test/java/com/changyow/mediadler/data/post)

## 預期行為

在現有建置流程加入 `./gradlew :app:testDebugUnitTest`，讓 App 單元測試結果出現在每次分支推送及 Pull Request 的建置檢查中。 [建置流程](../.github/workflows/build.yml#L45)

## 驗收條件

- 觸發一次 GitHub Actions 建置，確認 `:core:test`、`:app:testDebugUnitTest` 和 `:app:assembleDebug` 均成功執行。
- 確認 App 單元測試結果包含貼文備份格式、Threads 解析與 X／Instagram 解析測試。App 單元測試失敗時，建置檢查應標記失敗。
