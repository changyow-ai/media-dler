# 在 GitHub Actions 執行 App 單元測試

## 目前行為

每次分支推送及 Pull Request 都會觸發 [build](../.github/workflows/build.yml#L45)。流程依序執行 HLS 的 Python 測試、`:core:test` 和 `:app:testDebugUnitTest`，通過後才建置 Debug APK。任一測試步驟失敗，建置檢查就會失敗。

在本機執行 `./gradlew :app:testDebugUnitTest` 可跑相同的 App 單元測試，包含[貼文備份格式、Threads 與 X／Instagram 解析](../app/src/test/java/com/changyow/mediadler/data/post)。測試報告位於 `app/build/reports/tests/testDebugUnitTest/index.html`。

## 驗收條件

- 觸發一次 GitHub Actions 建置，確認 `:core:test`、`:app:testDebugUnitTest` 和 `:app:assembleDebug` 均成功執行。
- 確認 App 單元測試結果包含貼文備份格式、Threads 解析與 X／Instagram 解析測試。App 單元測試失敗時，建置檢查應標記失敗。
