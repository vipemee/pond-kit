package io.github.vipemee.pond

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Where the account and the groups are kept, always encrypted. A write must be finished when the call
 * returns, and throw when it failed: group keys must be on disk before anything is sent with them.
 */
interface PondStorage {
    fun loadAccount(): LoginFlow.Account?
    /** Null: signed out, forget it. */
    fun saveAccount(account: LoginFlow.Account?)
    fun loadGroups(): String?
    /** Null: forget them. */
    fun saveGroups(text: String?)
}

/** `account.bin` and `groups.bin` in the app's private files. An app that keeps its account elsewhere overrides those two calls. */
open class FileStorage(context: Context, keyAlias: String) : PondStorage {
    private val accountFile = SecretFile(context, "account.bin", keyAlias)
    private val groupsFile = SecretFile(context, "groups.bin", keyAlias)

    override fun loadAccount(): LoginFlow.Account? = accountFile.read()?.let {
        val o = JSONObject(it)
        LoginFlow.Account(o.getString("server"), o.getString("login"), o.getString("password"))
    }

    override fun saveAccount(account: LoginFlow.Account?) = accountFile.set(
        account?.let { JSONObject().put("server", it.server).put("login", it.login).put("password", it.appPassword).toString() },
    )

    override fun loadGroups(): String? = groupsFile.read()
    override fun saveGroups(text: String?) = groupsFile.set(text)

    private fun SecretFile.set(text: String?) = if (text == null) delete() else write(text)
}

/** A small file encrypted with the key [alias], which never leaves the Android Keystore; written atomically. */
class SecretFile(context: Context, private val name: String, private val alias: String) {
    private val file = AtomicFile(File(context.filesDir, name))

    private fun key(): SecretKey = synchronized(SecretFile::class.java) { existingKey() ?: createKey() }

    private fun existingKey() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(alias, null) as SecretKey?

    private fun createKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    /** Null when there is nothing yet. Throws when the file cannot be decrypted: it is never overwritten blindly. */
    fun read(): String? {
        if (!file.baseFile.exists()) return null
        val data = file.readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        // Never a new key here: it would take the place of the one that reads this file.
        val key = synchronized(SecretFile::class.java) { existingKey() } ?: throw IOException("no key for $name")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
        cipher.updateAAD(name.toByteArray())
        return String(cipher.doFinal(data, 12, data.size - 12))
    }

    fun write(text: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(name.toByteArray())
        val data = cipher.iv + cipher.doFinal(text.toByteArray())
        val out = file.startWrite()
        try {
            out.write(data)
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    fun delete() = file.delete()
}
