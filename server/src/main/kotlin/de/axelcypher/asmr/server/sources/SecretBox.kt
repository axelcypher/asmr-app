package de.axelcypher.asmr.server.sources

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

/** AES-256-GCM. Der Schlüssel liegt neben der Datenbank, nicht darin: ein Datenbank-Dump allein verrät nichts. */
class SecretBox(key: ByteArray) {
    private val key = SecretKeySpec(key.also { require(it.size == KEY_BYTES) { "Schlüssel muss $KEY_BYTES Bytes haben" } }, "AES")

    /** [context] bindet den Wert an seinen Platz, damit er sich nicht unter anderem Namen einsetzen lässt. */
    fun seal(value: String, context: String): String {
        val nonce = ByteArray(NONCE_BYTES).also(SecureRandom()::nextBytes)
        val sealed = cipher(Cipher.ENCRYPT_MODE, nonce, context).doFinal(value.toByteArray())
        return Base64.getEncoder().encodeToString(nonce + sealed)
    }

    /** Null, wenn der Schlüssel nicht (mehr) passt. */
    fun open(sealed: String, context: String): String? = try {
        val bytes = Base64.getDecoder().decode(sealed)
        cipher(Cipher.DECRYPT_MODE, bytes.copyOf(NONCE_BYTES), context)
            .doFinal(bytes, NONCE_BYTES, bytes.size - NONCE_BYTES).decodeToString()
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun cipher(mode: Int, nonce: ByteArray, context: String) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, key, GCMParameterSpec(128, nonce))
        updateAAD(context.toByteArray())
    }

    companion object {
        private const val KEY_BYTES = 32
        private const val NONCE_BYTES = 12

        /** Liest den Schlüssel; beim ersten Start wird er erzeugt, lesbar nur für den Server. */
        fun fromFile(file: Path): SecretBox {
            // Eine beschädigte Datei öffnet ohnehin nichts mehr: dann gelten die Anmeldungen als abgelaufen.
            if (!file.exists() || file.fileSize() != KEY_BYTES.toLong()) {
                val temp = file.resolveSibling("${file.fileName}.part")
                Files.deleteIfExists(temp)
                Files.createFile(temp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                temp.writeBytes(ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes))
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
            return SecretBox(file.readBytes())
        }
    }
}
