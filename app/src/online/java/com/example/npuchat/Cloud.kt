package com.example.npuchat

import android.content.Context
import android.content.pm.ApplicationInfo
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.concurrent.thread

/** 阿里云百炼上的模型。API Key 用系统密钥库加密后存在应用私有目录里，不显示，也不写进日志。 */
object Cloud {
    val models = listOf(
        CloudModel("qwen4-max", "Qwen4 Max"),
        CloudModel("qwen4-35b-a3b", "Qwen4 35B"),
        CloudModel("deepseek-v4.1-flash-1214", "DeepSeek V4.1 Flash"),
    )

    private const val KEY_SECRET = "secret"
    private const val KEY_ADDRESS = "address"
    private const val KEY_USED = "used:"
    private const val ALIAS = "cloud"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_SIZE = 12

    private fun preferences(context: Context) = context.getSharedPreferences("cloud", Context.MODE_PRIVATE)

    fun hasKey(context: Context) = preferences(context).contains(KEY_SECRET)

    /** 传空字符串表示删除。 */
    fun saveKey(context: Context, key: String) {
        val editor = preferences(context).edit()
        if (key.isBlank()) editor.remove(KEY_SECRET).apply()
        else {
            val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, secretKey()) }
            val sealed = cipher.iv + cipher.doFinal(key.trim().toByteArray())
            editor.putString(KEY_SECRET, Base64.encodeToString(sealed, Base64.NO_WRAP)).apply()
        }
    }

    private fun key(context: Context): String {
        val sealed = Base64.decode(preferences(context).getString(KEY_SECRET, null) ?: throw CloudException("还没有填写 API Key"), Base64.NO_WRAP)
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, sealed, 0, IV_SIZE))
            String(cipher.doFinal(sealed, IV_SIZE, sealed.size - IV_SIZE))
        } catch (e: Exception) {
            throw CloudException("保存的 API Key 读不出来，请在云端设置里重新填写")
        }
    }

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as SecretKey?)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    fun address(context: Context) = preferences(context).getString(KEY_ADDRESS, null) ?: CloudClient.DEFAULT_ADDRESS

    /** 不是百炼的地址时不保存，返回 false，免得把 API Key 发到别处。 */
    fun saveAddress(context: Context, text: String): Boolean {
        val debug = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val address = CloudClient.normalizeAddress(text, allowLocal = debug) ?: return false
        preferences(context).edit().putString(KEY_ADDRESS, address).apply()
        return true
    }

    /** 在这台手机上用掉的，只供参考，准确数字以百炼控制台为准。 */
    fun usedTokens(context: Context, id: String) = preferences(context).getLong(KEY_USED + id, 0)

    @Synchronized
    private fun addUsed(context: Context, id: String, tokens: Int) =
        preferences(context).edit().putLong(KEY_USED + id, usedTokens(context, id) + tokens).apply()

    /** 回调在后台线程，取消时在调用者的线程。[onEnd] 只调用一次，之后不再有 [onText]。 */
    fun send(
        context: Context, model: Model, summary: String, history: List<ChatEngine.Turn>, question: ChatEngine.Question,
        onText: (String) -> Unit, onEnd: (ChatEngine.End) -> Unit,
    ): Generation {
        val id = checkNotNull(model.cloud).id
        val call = CloudClient.Call(onText, onEnd)
        thread(name = "cloud") {
            call.run {
                val messages = CloudClient.messages(summary, history, question, model.contextTokens)
                CloudClient(address(context), key(context)).chat(id, messages, call) { used -> addUsed(context, id, used) }
            }
        }
        return call
    }
}
