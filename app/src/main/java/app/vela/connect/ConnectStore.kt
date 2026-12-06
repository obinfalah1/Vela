package app.vela.connect

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.vela.connect.proto.Hex
import app.vela.connect.proto.PairedPhone
import app.vela.connect.proto.PairingStore
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The paired phone, kept in a private preference file. The pairing key is encrypted with an AES
 * key that lives in the Android Keystore and never leaves it, so a copy of the app's files alone
 * does not reveal the key. The preference file is left out of backups (backup_rules.xml).
 */
class ConnectStore(context: Context) : PairingStore {
    private val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override fun load(): PairedPhone? = runCatching {
        val id = prefs.getString("phone_id", null) ?: return null
        val wrapped = prefs.getString("key", null) ?: return null
        val iv = prefs.getString("key_iv", null) ?: return null
        PairedPhone(
            Hex.bytes(id), prefs.getString("phone_name", "iPhone") ?: "iPhone",
            Hex.bytes(prefs.getString("car_id", null) ?: return null),
            unwrap(Hex.bytes(wrapped), Hex.bytes(iv)), prefs.getLong("paired_at", 0),
        )
    }.getOrNull()

    override fun save(p: PairedPhone) {
        val (ct, iv) = wrap(p.key)
        prefs.edit()
            .putString("phone_id", Hex.of(p.phoneId)).putString("phone_name", p.phoneName)
            .putString("car_id", Hex.of(p.carId)).putString("key", Hex.of(ct)).putString("key_iv", Hex.of(iv))
            .putLong("paired_at", p.pairedAtMs).commit()
    }

    override fun clear() {
        prefs.edit().remove("phone_id").remove("phone_name").remove("key").remove("key_iv").remove("paired_at").commit()
        // car_id stays: the car keeps one identity across phones.
    }

    private fun keystoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return g.generateKey()
    }

    private fun wrap(plain: ByteArray): Pair<ByteArray, ByteArray> {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, keystoreKey())
        return c.doFinal(plain) to c.iv
    }

    private fun unwrap(ct: ByteArray, iv: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, iv))
        return c.doFinal(ct)
    }

    companion object {
        const val FILE = "vela_connect_pairing"
        private const val ALIAS = "vela_connect_pairing_v1"
    }
}

/** User choices and the last delivery, in their own preference file (no secrets here). */
object ConnectPrefs {
    const val FILE = "vela_connect"
    private fun p(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun enabled(c: Context) = p(c).getBoolean("enabled", false)
    fun setEnabled(c: Context, on: Boolean) = p(c).edit().putBoolean("enabled", on).apply()
    fun autoNav(c: Context) = p(c).getBoolean("auto_nav", true)
    fun setAutoNav(c: Context, on: Boolean) = p(c).edit().putBoolean("auto_nav", on).apply()
    fun carName(c: Context): String = p(c).getString("car_name", null) ?: defaultCarName()
    fun setCarName(c: Context, name: String) = p(c).edit().putString("car_name", name.trim().take(40)).apply()

    /** Only the most recent destination is kept, for the settings screen: no history. */
    fun setLast(c: Context, label: String, state: String, atMs: Long) =
        p(c).edit().putString("last_label", label).putString("last_state", state).putLong("last_at", atMs).apply()
    fun last(c: Context): Triple<String, String, Long>? {
        val l = p(c).getString("last_label", null) ?: return null
        return Triple(l, p(c).getString("last_state", "") ?: "", p(c).getLong("last_at", 0))
    }
    fun clearLast(c: Context) = p(c).edit().remove("last_label").remove("last_state").remove("last_at").apply()

    private fun defaultCarName(): String {
        val m = android.os.Build.MODEL?.trim().orEmpty()
        return if (m.isEmpty()) "My car" else "Car ($m)".take(40)
    }
}
