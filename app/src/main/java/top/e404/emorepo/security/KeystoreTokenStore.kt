package top.e404.emorepo.security

import android.content.Context

class KeystoreTokenStore(context: Context) {
    private val delegate = KeystoreAesGcmStore(
        context = context,
        preferencesName = PREFERENCES_NAME,
        keyAlias = KEY_ALIAS,
        cipherTextKey = KEY_CIPHER_TEXT,
        ivKey = KEY_IV,
        decryptErrorMessage = "无法解密 Git Token，请重新输入",
    )

    fun hasToken(): Boolean = delegate.hasValue()

    fun read(): String? = delegate.read()

    fun save(token: String?) = delegate.save(token)

    fun clear() = delegate.clear()

    companion object {
        private const val PREFERENCES_NAME = "emorepo_credentials"
        private const val KEY_CIPHER_TEXT = "git_token_cipher_text"
        private const val KEY_IV = "git_token_iv"
        private const val KEY_ALIAS = "top.e404.emorepo.git-token"
    }
}
