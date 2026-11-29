package com.pixelroot.hushgram

import android.content.SharedPreferences

/**
 * Lightweight companion <-> Vector runtime configuration synced via Vector RemotePreferences.
 * Most HushGram toggles live inside Instagram's native HushGram Settings screen; these cover
 * build-time resource/manifest features ported to Vector runtime hooks (Pure Black, Ad ID block).
 */
data class HushGramVectorConfig(
    val masterEnabled: Boolean = true,
    val pureBlackEnabled: Boolean = true,
    val blockAdIdEnabled: Boolean = true,
) {
    fun writeTo(prefs: SharedPreferences, commitSync: Boolean = true) {
        val ed = prefs.edit()
            .putBoolean(KEY_MASTER_ENABLED, masterEnabled)
            .putBoolean(KEY_PURE_BLACK, pureBlackEnabled)
            .putBoolean(KEY_BLOCK_AD_ID, blockAdIdEnabled)
        if (commitSync) ed.commit() else ed.apply()
    }

    companion object {
        const val TARGET_PACKAGE = "com.instagram.android"
        const val TARGET_MAIN_ACTIVITY = "com.instagram.mainactivity.InstagramMainActivity"
        const val PREFS_GROUP = "hushgram_vector_prefs"

        private const val KEY_MASTER_ENABLED = "master_enabled"
        private const val KEY_PURE_BLACK = "pure_black_enabled"
        private const val KEY_BLOCK_AD_ID = "block_ad_id_enabled"

        fun readFrom(prefs: SharedPreferences?): HushGramVectorConfig {
            if (prefs == null) return HushGramVectorConfig()
            return HushGramVectorConfig(
                masterEnabled = prefs.getBoolean(KEY_MASTER_ENABLED, true),
                pureBlackEnabled = prefs.getBoolean(KEY_PURE_BLACK, true),
                blockAdIdEnabled = prefs.getBoolean(KEY_BLOCK_AD_ID, true),
            )
        }
    }
}
