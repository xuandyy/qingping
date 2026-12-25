package com.qingping.app.data

import android.content.Context
import com.qingping.app.engine.SkipRuleConfig
import com.qingping.app.engine.rules.CustomOcrRule
import com.qingping.app.engine.rules.ExternalRuleBundle
import com.qingping.app.engine.rules.ExternalRuleJsonCodec
import com.qingping.app.engine.rules.ExternalRuleParserAndValidator
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

class RuleGovernanceStore internal constructor(private val storageDir: File) {

    constructor(context: Context) : this(
        File((context.applicationContext ?: context).filesDir, RULES_DIR_NAME)
    )

    private val lock = Any()

    private val targetFile: File
        get() = File(storageDir, EXTERNAL_RULES_FILE_NAME)

    private val tempFile: File
        get() = File(storageDir, "$EXTERNAL_RULES_FILE_NAME.tmp")

    private val customOcrTargetFile: File
        get() = File(storageDir, CUSTOM_OCR_RULES_FILE_NAME)

    private val customOcrTempFile: File
        get() = File(storageDir, "$CUSTOM_OCR_RULES_FILE_NAME.tmp")

    fun loadExternalBundle(builtinConfig: SkipRuleConfig? = null): ExternalRuleBundle? = synchronized(lock) {
        val file = targetFile
        if (!file.exists() || !file.isFile) return null
        if (file.length() > ExternalRuleParserAndValidator.MAX_RAW_BYTES) return null
        val raw = try {
            file.readText(Charsets.UTF_8)
        } catch (_: IOException) {
            return null
        }
        return ExternalRuleJsonCodec.fromStorageJson(raw, builtinConfig)
    }

    fun saveExternalBundle(bundle: ExternalRuleBundle): Boolean = synchronized(lock) {
        val payload = ExternalRuleJsonCodec.toJson(bundle).toByteArray(Charsets.UTF_8)
        writeAtomicallyLocked(payload, tempFile, targetFile)
    }

    fun clearExternalBundle(): Boolean = synchronized(lock) {
        val tmp = tempFile
        if (tmp.exists()) {
            tmp.delete()
        }
        val file = targetFile
        if (!file.exists()) {
            true
        } else {
            file.delete()
        }
    }

    fun loadLocalCustomOcrRules(builtinConfig: SkipRuleConfig? = null): List<CustomOcrRule> = synchronized(lock) {
        val file = customOcrTargetFile
        if (!file.exists() || !file.isFile) return emptyList()
        if (file.length() > ExternalRuleParserAndValidator.MAX_RAW_BYTES) return emptyList()
        val raw = try {
            file.readText(Charsets.UTF_8)
        } catch (_: IOException) {
            return emptyList()
        }
        return ExternalRuleJsonCodec.decodeLocalCustomOcrRules(raw, builtinConfig)
    }

    fun saveLocalCustomOcrRules(rules: List<CustomOcrRule>): Boolean = synchronized(lock) {
        val payload = ExternalRuleJsonCodec.encodeLocalCustomOcrRules(rules).toByteArray(Charsets.UTF_8)
        writeAtomicallyLocked(payload, customOcrTempFile, customOcrTargetFile)
    }

    private fun writeAtomicallyLocked(payload: ByteArray, tmp: File, target: File): Boolean {
        if (!storageDir.exists() && !storageDir.mkdirs()) {
            return false
        }
        if (payload.size > ExternalRuleParserAndValidator.MAX_RAW_BYTES) {
            return false
        }
        return try {
            FileOutputStream(tmp).use { fos ->
                fos.write(payload)
                fos.flush()
                try {
                    fos.fd.sync()
                } catch (_: IOException) {
                    // Best-effort sync before atomic rename
                }
            }
            if (!tmp.renameTo(target)) {
                tmp.delete()
                false
            } else {
                true
            }
        } catch (_: IOException) {
            tmp.delete()
            false
        }
    }

    companion object {
        private const val RULES_DIR_NAME = "rules"
        private const val EXTERNAL_RULES_FILE_NAME = "external_rules.json"
        private const val CUSTOM_OCR_RULES_FILE_NAME = "custom_ocr_rules.json"
    }
}
