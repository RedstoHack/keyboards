package com.kryptos.android.store

import com.kryptos.android.core.randomBytes
import com.kryptos.android.signal.Profile
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Argon2Parameters
import org.bouncycastle.crypto.params.KeyParameter

/** Per-profile storage cipher choices. */
enum class ProfileCipher(val id: String, val code: Int, val title: String) {
    BUILTIN("builtin", 0, "Built-in"),
    AES_GCM("aes256gcm", 1, "AES-256-GCM"),
    CHACHA("chacha20poly1305", 2, "ChaCha20-Poly1305"),
    XCHACHA("xchacha20poly1305", 3, "XChaCha20-Poly1305");

    companion object {
        fun byId(id: String?): ProfileCipher = entries.firstOrNull { it.id == id } ?: BUILTIN
        fun byCode(code: Int): ProfileCipher? = entries.firstOrNull { it.code == code }
    }
}

/** Argon2 parameters (stored in the profile index, not secret). */
data class Argon2Settings(
    val variant: String = "id",
    val memoryMiB: Int = 64,
    val iterations: Int = 3,
    val parallelism: Int = 2,
) {
    fun sane(): Argon2Settings = Argon2Settings(
        variant = if (variant in listOf("id", "i", "d")) variant else "id",
        memoryMiB = memoryMiB.coerceIn(8, 512),
        iterations = iterations.coerceIn(1, 20),
        parallelism = parallelism.coerceIn(1, 8),
    )

    fun encode(): String = "$variant:$memoryMiB:$iterations:$parallelism"

    companion object {
        fun decode(s: String): Argon2Settings? {
            val p = s.split(":")
            if (p.size != 4) return null
            return Argon2Settings(
                p[0], p[1].toIntOrNull() ?: return null,
                p[2].toIntOrNull() ?: return null, p[3].toIntOrNull() ?: return null,
            ).sane()
        }
    }
}

class ProfileLockedException(id: String) : IllegalStateException("profile $id is locked")

/**
 * Optional extra encryption envelope around the identity/meta/store files of a profile
 * (applied on top of the Keystore-sealed SecureStore). Key either random (kept in the
 * SecureStore) or derived from a passphrase with Argon2.
 */
object ProfileCrypto {
    private val MAGIC = byteArrayOf(0x4B, 0x50, 0x43, 0x31) // KPC1
    private val PREFIXES = listOf("identity.", "meta.", "store.")
    private const val KEY_LEN = 32
    private const val AEAD_TAG = 16

    private val keys = ConcurrentHashMap<String, ByteArray>()
    private val pending = ConcurrentHashMap<String, Profile>()
    private val rng = SecureRandom()

    fun register(profile: Profile) { pending[profile.id] = profile }
    fun unregister(id: String) { pending.remove(id); keys.remove(id)?.fill(0) }

    private fun profileOf(id: String): Profile? =
        pending[id] ?: com.kryptos.android.signal.SignalService.profiles.value.firstOrNull { it.id == id }

    internal fun profileIdOf(name: String): String? {
        for (p in PREFIXES) if (name.startsWith(p)) return name.substring(p.length).takeIf { it.isNotEmpty() }
        return null
    }

    fun isWrapped(blob: ByteArray): Boolean =
        blob.size > MAGIC.size + 2 && MAGIC.indices.all { blob[it] == MAGIC[it] }

    fun needsPassphrase(p: Profile): Boolean = p.cipher != ProfileCipher.BUILTIN.id && p.salt.isNotEmpty()

    fun isUnlocked(id: String): Boolean {
        val p = profileOf(id) ?: return true
        return !needsPassphrase(p) || keys.containsKey(id)
    }

    /** Derive the key from a passphrase; the profile stays locked until [verify] accepts it. */
    fun deriveKey(settings: Argon2Settings, salt: ByteArray, passphrase: CharArray): ByteArray {
        val s = settings.sane()
        val type = when (s.variant) {
            "i" -> Argon2Parameters.ARGON2_i
            "d" -> Argon2Parameters.ARGON2_d
            else -> Argon2Parameters.ARGON2_id
        }
        val params = Argon2Parameters.Builder(type)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withIterations(s.iterations)
            .withMemoryAsKB(s.memoryMiB * 1024)
            .withParallelism(s.parallelism)
            .withSalt(salt)
            .build()
        val gen = Argon2BytesGenerator()
        gen.init(params)
        val out = ByteArray(KEY_LEN)
        val pw = String(passphrase).toByteArray(Charsets.UTF_8)
        try {
            gen.generateBytes(pw, out)
        } finally {
            pw.fill(0)
        }
        return out
    }

    /** Prepare a brand-new profile; returns the profile with salt/kdf filled in. */
    fun prepareNew(
        base: Profile,
        cipher: ProfileCipher,
        passphrase: CharArray?,
        argon: Argon2Settings,
    ): Profile {
        if (cipher == ProfileCipher.BUILTIN) return base
        val usePass = passphrase != null && passphrase.isNotEmpty()
        val p: Profile
        if (usePass) {
            val salt = randomBytes(16)
            val s = argon.sane()
            p = base.copy(cipher = cipher.id, kdf = s.encode(), salt = java.util.Base64.getEncoder().encodeToString(salt))
            keys[p.id] = deriveKey(s, salt, passphrase!!)
        } else {
            p = base.copy(cipher = cipher.id, kdf = "", salt = "")
            val k = randomBytes(KEY_LEN)
            SecureStore.write("pkey.${p.id}", k)
            keys[p.id] = k
        }
        register(p)
        return p
    }

    /** Try a passphrase for an existing profile. */
    fun unlock(profile: Profile, passphrase: CharArray): Boolean {
        if (!needsPassphrase(profile)) return true
        val s = Argon2Settings.decode(profile.kdf) ?: return false
        val salt = runCatching { java.util.Base64.getDecoder().decode(profile.salt) }.getOrNull() ?: return false
        val key = deriveKey(s, salt, passphrase)
        val probe = SecureStore.readRaw("identity.${profile.id}")
        val ok = probe == null || (isWrapped(probe) && unwrap(profile, probe, "identity.${profile.id}", key) != null)
        if (ok) keys[profile.id] = key else key.fill(0)
        return ok
    }

    fun lockAllExcept(keep: String?) {
        for (id in keys.keys.toList()) {
            val p = profileOf(id)
            if (id != keep && p != null && needsPassphrase(p)) keys.remove(id)?.fill(0)
        }
    }

    fun lockAll() = lockAllExcept(null)

    private fun keyFor(p: Profile): ByteArray {
        keys[p.id]?.let { return it }
        if (needsPassphrase(p)) throw ProfileLockedException(p.id)
        val stored = SecureStore.readRaw("pkey.${p.id}") ?: throw IllegalStateException("profile key missing")
        keys[p.id] = stored
        return stored
    }

    /** Wrap data for storage under [name] if its profile uses a custom cipher. */
    fun wrapIfNeeded(name: String, data: ByteArray): ByteArray {
        val id = profileIdOf(name) ?: return data
        val p = profileOf(id) ?: return data
        val cipher = ProfileCipher.byId(p.cipher)
        if (cipher == ProfileCipher.BUILTIN) return data
        val key = keyFor(p)
        val nonce = randomBytes(if (cipher == ProfileCipher.XCHACHA) 24 else 12)
        val aad = MAGIC + byteArrayOf(cipher.code.toByte()) + name.toByteArray(Charsets.UTF_8)
        val ct = aeadSeal(cipher, key, nonce, aad, data)
        return MAGIC + byteArrayOf(cipher.code.toByte()) + nonce + ct
    }

    /** Unwrap data read from storage under [name]; passes through unwrapped data. */
    fun unwrapIfNeeded(name: String, blob: ByteArray): ByteArray? {
        if (!isWrapped(blob)) return blob
        val id = profileIdOf(name) ?: return null
        val p = profileOf(id) ?: return null
        val key = keyFor(p)
        return unwrap(p, blob, name, key)
    }

    private fun unwrap(p: Profile, blob: ByteArray, name: String, key: ByteArray): ByteArray? {
        val cipher = ProfileCipher.byCode(blob[MAGIC.size].toInt()) ?: return null
        val nl = if (cipher == ProfileCipher.XCHACHA) 24 else 12
        val start = MAGIC.size + 1
        if (blob.size < start + nl + AEAD_TAG) return null
        val nonce = blob.copyOfRange(start, start + nl)
        val ct = blob.copyOfRange(start + nl, blob.size)
        val aad = MAGIC + byteArrayOf(cipher.code.toByte()) + name.toByteArray(Charsets.UTF_8)
        return runCatching { aeadOpen(cipher, key, nonce, aad, ct) }.getOrNull()
    }

    private fun aeadSeal(c: ProfileCipher, key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray): ByteArray =
        when (c) {
            ProfileCipher.AES_GCM -> {
                val ci = Cipher.getInstance("AES/GCM/NoPadding")
                ci.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                ci.updateAAD(aad)
                ci.doFinal(data)
            }
            ProfileCipher.CHACHA -> chacha(true, key, nonce, aad, data)
            ProfileCipher.XCHACHA -> {
                val sub = hchacha20(key, nonce.copyOfRange(0, 16))
                chacha(true, sub, byteArrayOf(0, 0, 0, 0) + nonce.copyOfRange(16, 24), aad, data)
            }
            ProfileCipher.BUILTIN -> data
        }

    private fun aeadOpen(c: ProfileCipher, key: ByteArray, nonce: ByteArray, aad: ByteArray, ct: ByteArray): ByteArray =
        when (c) {
            ProfileCipher.AES_GCM -> {
                val ci = Cipher.getInstance("AES/GCM/NoPadding")
                ci.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                ci.updateAAD(aad)
                ci.doFinal(ct)
            }
            ProfileCipher.CHACHA -> chacha(false, key, nonce, aad, ct)
            ProfileCipher.XCHACHA -> {
                val sub = hchacha20(key, nonce.copyOfRange(0, 16))
                chacha(false, sub, byteArrayOf(0, 0, 0, 0) + nonce.copyOfRange(16, 24), aad, ct)
            }
            ProfileCipher.BUILTIN -> ct
        }

    private fun chacha(enc: Boolean, key: ByteArray, nonce: ByteArray, aad: ByteArray, input: ByteArray): ByteArray {
        val c = ChaCha20Poly1305()
        c.init(enc, AEADParameters(KeyParameter(key), 128, nonce, aad))
        val out = ByteArray(c.getOutputSize(input.size))
        var n = c.processBytes(input, 0, input.size, out, 0)
        n += c.doFinal(out, n)
        return if (n == out.size) out else out.copyOf(n)
    }

    private fun hchacha20(key: ByteArray, nonce16: ByteArray): ByteArray {
        val s = IntArray(16)
        s[0] = 0x61707865; s[1] = 0x3320646e; s[2] = 0x79622d32; s[3] = 0x6b206574
        for (i in 0 until 8) s[4 + i] = le32(key, i * 4)
        for (i in 0 until 4) s[12 + i] = le32(nonce16, i * 4)
        fun qr(a: Int, b: Int, c: Int, d: Int) {
            s[a] += s[b]; s[d] = Integer.rotateLeft(s[d] xor s[a], 16)
            s[c] += s[d]; s[b] = Integer.rotateLeft(s[b] xor s[c], 12)
            s[a] += s[b]; s[d] = Integer.rotateLeft(s[d] xor s[a], 8)
            s[c] += s[d]; s[b] = Integer.rotateLeft(s[b] xor s[c], 7)
        }
        repeat(10) {
            qr(0, 4, 8, 12); qr(1, 5, 9, 13); qr(2, 6, 10, 14); qr(3, 7, 11, 15)
            qr(0, 5, 10, 15); qr(1, 6, 11, 12); qr(2, 7, 8, 13); qr(3, 4, 9, 14)
        }
        val out = ByteArray(32)
        val idx = intArrayOf(0, 1, 2, 3, 12, 13, 14, 15)
        for (i in 0 until 8) {
            val v = s[idx[i]]
            out[i * 4] = v.toByte(); out[i * 4 + 1] = (v ushr 8).toByte()
            out[i * 4 + 2] = (v ushr 16).toByte(); out[i * 4 + 3] = (v ushr 24).toByte()
        }
        return out
    }

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or
            ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)
}
