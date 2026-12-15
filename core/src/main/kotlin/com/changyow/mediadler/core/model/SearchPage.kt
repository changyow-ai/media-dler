package com.changyow.mediadler.core.model

import com.changyow.mediadler.core.extract.SiteId

data class SearchItem(
    val siteId: SiteId,
    val id: String,
    val title: String,
    val catalogUrl: String,
    val thumbnailUrl: String? = null,
    val year: String? = null,
    val genre: String? = null,
    val progress: String? = null,
)

data class SearchCursor(val url: String, val page: Int, val read: Int)

data class SearchPage(
    val items: List<SearchItem>,
    val next: SearchCursor? = null,
    val total: Int? = null,
)

class SearchFailure(val reason: Reason, cause: Throwable? = null) : Exception(reason.description, cause) {
    enum class Reason(val description: String) {
        NETWORK("無法連線，請檢查網路後重試"),
        VERIFICATION("網站要求驗證"),
        STRUCTURE("無法辨識搜尋結果，網站格式可能已變更"),
        HTTP("網站暫時無法使用，請稍後重試"),
    }
}
