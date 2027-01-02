package com.lunaexplorer.app.storage.cryptomator

import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.cryptomator.cryptolib.api.Cryptor
import org.cryptomator.cryptolib.api.CryptorProvider
import org.cryptomator.cryptolib.api.InvalidPassphraseException
import org.cryptomator.cryptolib.api.Masterkey
import org.cryptomator.cryptolib.common.MasterkeyFileAccess
import org.cryptomator.cryptolib.common.MasterkeyFileValidator

internal const val VAULT_FILE = "vault.cryptomator"
internal const val KEY_FILE = "masterkey.cryptomator"
private const val KEY_ID = "masterkeyfile:masterkey.cryptomator"
private const val CONFIG_LIMIT = 64 * 1024

internal fun invalidVault(): Nothing = throw StorageException(StorageError.IO, "Invalid Cryptomator vault")
internal fun unsupportedVault(): Nothing = throw StorageException(StorageError.UNSUPPORTED, "Unsupported Cryptomator vault")
internal fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

internal fun CryptomatorStore.metadata(path: String, limit: Int): ByteArray = read(path).use { input ->
    val bytes = ByteArray(limit + 1)
    var n = 0
    while (n < bytes.size) {
        val count = input.read(bytes, n, bytes.size - n)
        if (count < 0) break
        if (count == 0) invalidVault()
        n += count
    }
    if (n > limit) invalidVault()
    bytes.copyOf(n)
}

internal fun VaultOutputStream.publish(bytes: ByteArray) {
    try {
        write(bytes)
        close()
    } catch (error: Throwable) {
        abort()
        throw error
    }
}

internal class CryptomatorConfig(
    val cryptor: Cryptor,
    val token: ByteArray,
    val keyDigest: ByteArray,
    val shorteningThreshold: Int,
) {
    companion object {
        fun load(store: CryptomatorStore, password: ByteArray, create: Boolean): CryptomatorConfig {
            val rng = SecureRandom()
            val keyfile = MasterkeyFileAccess(byteArrayOf(), rng)
            val chars = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(password))
            try {
                val form = Normalizer.Form.NFC
                val passphrase = if (Normalizer.isNormalized(chars, form)) chars else Normalizer.normalize(chars, form)
                if (create) {
                    if (store.list("").isNotEmpty()) throw StorageException(StorageError.CONFLICT, "Vault folder must be empty")
                    Masterkey.generate(rng).use { key ->
                        val wrapped = ByteArrayOutputStream().also { keyfile.persist(key, it, passphrase, 999) }.toByteArray()
                        val token = newToken(key)
                        store.write(KEY_FILE, false).publish(wrapped)
                        val result = verified(key, token, wrapped, rng)
                        try {
                            CryptomatorVolume.initialize(store, result)
                            store.write(VAULT_FILE, false).publish(token)
                            return result
                        } catch (error: Throwable) {
                            result.cryptor.close()
                            throw error
                        }
                    }
                }
                val token = store.metadata(VAULT_FILE, CONFIG_LIMIT)
                val wrapped = store.metadata(KEY_FILE, CONFIG_LIMIT)
                return keyfile.load(wrapped.inputStream(), passphrase) { parameters ->
                    val cost = parameters.scryptCostParam
                    // The unauthenticated key file chooses scrypt's memory allocation.
                    val r = parameters.scryptBlockSize
                    if (cost < 2 || (cost and (cost - 1)) != 0 || r <= 0 || cost.toLong() * r > 1_048_576) unsupportedVault()
                    try { MasterkeyFileValidator.DEFAULT.validate(parameters) }
                    catch (_: IOException) { unsupportedVault() }
                }.use { verified(it, token, wrapped, rng) }
            } catch (_: InvalidPassphraseException) {
                throw StorageException(StorageError.AUTH, "Cannot unlock vault")
            } catch (_: IllegalArgumentException) {
                invalidVault()
            } finally {
                if (chars.hasArray()) chars.array().fill('\u0000')
            }
        }

        private fun verified(key: Masterkey, token: ByteArray, wrapped: ByteArray, rng: SecureRandom): CryptomatorConfig {
            val parts = token.decodeToString().split('.')
            if (parts.size != 3) invalidVault()
            val header = decode(parts[0])
            if (header["kid"]?.jsonPrimitive?.content != KEY_ID || "crit" in header) unsupportedVault()
            val algorithm = when (header["alg"]?.jsonPrimitive?.content) {
                "HS256" -> "HmacSHA256"
                "HS384" -> "HmacSHA384"
                "HS512" -> "HmacSHA512"
                else -> unsupportedVault()
            }
            val actual = Base64.getUrlDecoder().decode(parts[2])
            if (!MessageDigest.isEqual(actual, sign(key, algorithm, "${parts[0]}.${parts[1]}"))) invalidVault()
            val claims = decode(parts[1])
            if (claims["format"]?.jsonPrimitive?.intOrNull != 8) unsupportedVault()
            val threshold = claims["shorteningThreshold"]?.jsonPrimitive?.intOrNull ?: invalidVault()
            if (threshold <= 0) invalidVault()
            val provider: CryptorProvider = when (claims["cipherCombo"]?.jsonPrimitive?.content) {
                "SIV_GCM" -> org.cryptomator.cryptolib.v2.CryptorProviderImpl()
                "SIV_CTRMAC" -> org.cryptomator.cryptolib.v1.CryptorProviderImpl()
                else -> unsupportedVault()
            }
            val cryptorKey = key.copy()
            try {
                return CryptomatorConfig(provider.provide(cryptorKey, rng), token, sha256(wrapped), threshold)
            } catch (error: Throwable) {
                cryptorKey.close()
                throw error
            }
        }

        private fun newToken(key: Masterkey): ByteArray {
            val header = buildJsonObject { put("alg", "HS256"); put("typ", "JWT"); put("kid", KEY_ID) }
            val payload = buildJsonObject {
                put("format", 8)
                put("cipherCombo", "SIV_GCM")
                put("shorteningThreshold", 220)
                put("jti", UUID.randomUUID().toString())
            }
            val encoder = Base64.getUrlEncoder().withoutPadding()
            val input = listOf(header, payload).joinToString(".") { encoder.encodeToString(it.toString().encodeToByteArray()) }
            return "$input.${encoder.encodeToString(sign(key, "HmacSHA256", input))}".encodeToByteArray()
        }

        private fun decode(encoded: String): JsonObject =
            Json.parseToJsonElement(Base64.getUrlDecoder().decode(encoded).decodeToString()).jsonObject

        private fun sign(key: Masterkey, algorithm: String, input: String): ByteArray =
            Mac.getInstance(algorithm).run {
                init(SecretKeySpec(key.encoded, algorithm))
                doFinal(input.toByteArray(Charsets.US_ASCII))
            }
    }
}
