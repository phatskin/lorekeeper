package local.oss.chronicle.features.feedback

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** Stores remote deletion capabilities encrypted with an app-private Android Keystore key. */
class FeedbackCapabilityStore(context: Context) {
    private val file = File(context.filesDir, "feedback/remote-capabilities.bin")
    private val lock = Any()

    fun put(reportId: String, capability: String) = synchronized(lock) {
        val values = read().apply { put(reportId, capability) }
        write(values)
    }

    fun get(reportId: String): String? = synchronized(lock) { read().optString(reportId).takeIf { it.isNotBlank() } }

    fun remove(reportId: String) = synchronized(lock) {
        val values = read()
        values.remove(reportId)
        write(values)
    }

    private fun read(): JSONObject {
        if (!file.isFile) return JSONObject()
        return runCatching {
            val encoded = android.util.Base64.decode(file.readText(), android.util.Base64.NO_WRAP)
            val iv = encoded.copyOfRange(0, 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            JSONObject(String(cipher.doFinal(encoded.copyOfRange(12, encoded.size)), Charsets.UTF_8))
        }.getOrDefault(JSONObject())
    }

    private fun write(values: JSONObject) {
        file.parentFile?.mkdirs()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.iv + cipher.doFinal(values.toString().toByteArray(Charsets.UTF_8))
        val temporary = File(file.parentFile, "${file.name}.tmp")
        temporary.writeText(android.util.Base64.encodeToString(encrypted, android.util.Base64.NO_WRAP))
        if (!temporary.renameTo(file)) { temporary.delete(); file.writeText(android.util.Base64.encodeToString(encrypted, android.util.Base64.NO_WRAP)) }
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    companion object { private const val KEY_ALIAS = "lorekeeper_feedback_capabilities" }
}
