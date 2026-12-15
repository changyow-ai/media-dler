package com.changyow.mediadler.data.ytdlp

import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

class WeightedHlsAdsTest {
    private val assets = WeightedHlsAds.MODULES.associateWith { it.toByteArray() }

    @Test fun `every runtime change isolates frozen decisions and partial downloads`() {
        val policy = WeightedHlsAds.policyBytes(assets, null)
        assertContentEquals(policy, WeightedHlsAds.policyBytes(assets.toMap(), null))
        WeightedHlsAds.MODULES.forEach { name ->
            val changed = assets + (name to (assets.getValue(name) + 1))
            assertNotEquals(WeightedHlsAds.identity(policy),
                WeightedHlsAds.identity(WeightedHlsAds.policyBytes(changed, null)), name)
        }
        assertNotEquals(WeightedHlsAds.identity(policy),
            WeightedHlsAds.identity(WeightedHlsAds.policyBytes(assets, "catalog".toByteArray())))
        assertFailsWith<IllegalArgumentException> {
            WeightedHlsAds.policyBytes(assets - "score_hls_ad_features.py", null)
        }
    }

    @Test fun `only the chosen HLS catalog is bound to the deployed file`() {
        val catalog = "site catalog".toByteArray()
        val bytes = WeightedHlsAds.policyBytes(assets, catalog)
        val policy = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        assertEquals(true, policy.getValue("known_catalog_enabled").jsonPrimitive.boolean)
        val hashes = policy.getValue("assets").jsonObject
        assertEquals(WeightedHlsAds.ASSETS.toSet(), hashes.keys)
        assertEquals(ConfirmedHlsAds.digest(catalog), hashes.getValue(WeightedHlsAds.CATALOG_FILE).jsonPrimitive.content)
        assertNotEquals(WeightedHlsAds.identity(bytes),
            WeightedHlsAds.identity(WeightedHlsAds.policyBytes(assets, catalog + 1)))
    }

    @Test fun `policy binds bundled OCR and source-specific catalog permission`() {
        val policy = Json.parseToJsonElement(WeightedHlsAds.policyBytes(assets, null).decodeToString()).jsonObject
        assertEquals(WeightedHlsAds.POLICY, policy.getValue("policy").jsonPrimitive.content)
        assertEquals(WeightedHlsAds.OCR_ENGINE, policy.getValue("ocr_engine").jsonPrimitive.content)
        assertEquals(false, policy.getValue("known_catalog_enabled").jsonPrimitive.boolean)
        assertEquals(WeightedHlsAds.MODULES.toSet(), policy.getValue("assets").jsonObject.keys)
    }
}
