package io.github.neutronlyrichook

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

internal interface Pan115SessionStore {
    fun loadSession(): Pan115Session?
    fun saveSession(session: Pan115Session)
    fun clearSession()
}

internal class Pan115RuntimeConfig(
    val streamSecret: String, val preferredPort: Int, val lastUploadCid: String, val lastUploadPath: String,
    val lastUploadAccount: String = "", val portMigrationPending: Boolean = false
) {
    fun withPort(port: Int, pending: Boolean) =
        Pan115RuntimeConfig(streamSecret, port, lastUploadCid, lastUploadPath, lastUploadAccount, pending)
}

internal class Pan115CredentialStore(context: Context) : Pan115SessionStore {
    private val session = AtomicFile(File(context.noBackupFilesDir, "nlh-pan115-session"))
    private val runtime = AtomicFile(File(context.noBackupFilesDir, "nlh-pan115-runtime"))

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
    }

    private fun read(file: AtomicFile): JSONObject? = storage {
        val data = try {
            file.readFully()
        } catch (error: FileNotFoundException) {
            if (file.baseFile.exists()) throw error
            return@storage null
        }
        require(data.size >= 29 && data[0] == 1.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 1, 12))
        cipher.updateAAD(file.baseFile.name.toByteArray())
        JSONObject(cipher.doFinal(data, 13, data.size - 13).toString(Charsets.UTF_8))
    }

    private fun write(file: AtomicFile, value: JSONObject) = storage {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        require(cipher.iv.size == 12)
        cipher.updateAAD(file.baseFile.name.toByteArray())
        val bytes = byteArrayOf(1) + cipher.iv + cipher.doFinal(value.toString().toByteArray())
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    @Synchronized override fun loadSession(): Pan115Session? = storage {
        val value = read(session) ?: return@storage null
        Pan115Session(
            Pan115Account(value.getString("id"), value.getString("name")),
            Pan115Tokens(value.getString("access_token"), value.getString("refresh_token"),
                value.optLong("expires_at").takeIf { it > 0 }, value.optBoolean("account_check_pending"))
        )
    }

    @Synchronized override fun saveSession(session: Pan115Session) {
        write(this.session, JSONObject()
            .put("id", session.account.id)
            .put("name", session.account.name)
            .put("access_token", session.tokens.access)
            .put("refresh_token", session.tokens.refresh)
            .put("expires_at", session.tokens.expiresAt)
            .put("account_check_pending", session.tokens.needsAccountCheck))
    }

    @Synchronized override fun clearSession() = storage { session.delete() }

    @Synchronized fun loadRuntime(): Pan115RuntimeConfig {
        val value = read(runtime)
        if (value == null) {
            return Pan115RuntimeConfig(pan115RandomKey(), PAN115_DEFAULT_PORT, "0", "/").also(::saveRuntime)
        }
        return storage {
            val secret = value.getString("streamSecret")
            require(Regex("[A-Za-z0-9_-]{22}").matches(secret))
            Pan115RuntimeConfig(secret, value.optInt("preferredPort", PAN115_DEFAULT_PORT).coerceIn(47115, 47135),
                value.optString("lastUploadCid", "0"), value.optString("lastUploadPath", "/"),
                value.optString("lastUploadAccount"), value.optBoolean("portMigrationPending"))
        }
    }

    @Synchronized fun saveRuntime(config: Pan115RuntimeConfig) {
        write(runtime, JSONObject().put("streamSecret", config.streamSecret).put("preferredPort", config.preferredPort)
            .put("lastUploadCid", config.lastUploadCid).put("lastUploadPath", config.lastUploadPath)
            .put("lastUploadAccount", config.lastUploadAccount).put("portMigrationPending", config.portMigrationPending))
    }

    private inline fun <T> storage(action: () -> T): T = try {
        action()
    } catch (_: Exception) {
        throw Pan115Exception(Pan115Problem.STORAGE)
    }

    private companion object {
        const val KEY_ALIAS = "nlh.pan115.aes.v1"
    }
}
