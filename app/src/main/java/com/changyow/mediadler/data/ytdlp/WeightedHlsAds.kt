package com.changyow.mediadler.data.ytdlp

import com.changyow.mediadler.data.ytdlp.ConfirmedHlsAds.digest
import java.io.File
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Every executable input is bound before choosing a download checkpoint directory. */
internal object WeightedHlsAds {
    const val POLICY = "weighted-hls-v3"
    const val OCR_ENGINE = "mlkit-chinese-16.0.1"
    const val CATALOG_FILE = "hls_ad_fingerprints.json"
    val MODULES = listOf("weighted_hls_ads.py", "probe_hls_ad_features.py", "score_hls_ad_features.py",
        "hls_ad_filter.py", "hls_resume.py", "hls_media_validation.py", "ad_analysis_checkpoint.py")
    val ASSETS = MODULES + CATALOG_FILE

    fun policyBytes(assets: Map<String, ByteArray>, catalog: ByteArray?): ByteArray {
        require(assets.keys == MODULES.toSet())
        return buildJsonObject {
            put("schema", 1)
            put("policy", POLICY)
            put("ocr_engine", OCR_ENGINE)
            // Change when the native OCR observation format or processing changes.
            put("ocr_adapter", "lines-confidence-top-left-v1")
            put("known_catalog_enabled", catalog != null)
            putJsonObject("assets") {
                MODULES.forEach { name -> put(name, digest(assets.getValue(name))) }
                catalog?.let { put(CATALOG_FILE, digest(it)) }
            }
        }.toString().toByteArray(Charsets.UTF_8)
    }

    fun identity(policy: ByteArray): String = "$POLICY\n${digest(policy)}"
    fun files(workDir: File) = ConfirmedHlsAds.files(workDir, POLICY)
}
