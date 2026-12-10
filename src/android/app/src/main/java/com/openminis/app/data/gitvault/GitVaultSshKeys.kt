package com.openminis.app.data.gitvault

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.RSAPrivateCrtKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * [T-coding-m13-vault] SSH key inspection and in-app key generation for the Git
 * vault, with nothing but `java.security` and `java.math`.
 *
 * Inspection ([inspect]) answers "is this a private key ssh can use, what type
 * is it, is it passphrase-protected, and what is its fingerprint" without ever
 * decrypting anything: an OpenSSH-format key carries its public half in clear in
 * the header, which is also where the copyable public key comes from.
 *
 * Generation ([generateEd25519]) produces an Ed25519 key in OpenSSH format.
 * Android has no Ed25519 `KeyPairGenerator` on every release this app supports
 * (minSdk 26), and adding a crypto library for one scalar multiplication is not
 * worth a dependency, so the public key is derived here with [BigInteger]
 * arithmetic straight from RFC 8032. It runs once per generated key (a few
 * milliseconds); it is not constant-time, which is acceptable for deriving a
 * public key on the user's own device and would not be for a signing service.
 * Only key GENERATION is implemented: signing stays with `ssh` in the sandbox.
 *
 * No function here logs, and no result's `toString` includes private material.
 */
class GitVaultSshKeyInfo(
    /** False when the text is not a private key ssh could load. */
    val ok: Boolean,
    /** "OpenSSH", "PEM (PKCS#1)", "PEM (SEC1)", "PEM (PKCS#8)", "PuTTY", or "". */
    val format: String,
    /** "ED25519", "RSA", "ECDSA", "DSA" or "" when it cannot be told without the passphrase. */
    val type: String,
    /** Key size in bits when known (RSA modulus, ECDSA curve, 256 for Ed25519), else 0. */
    val bits: Int,
    val encrypted: Boolean,
    /** `SHA256:…` as `ssh-keygen -l` prints it, or "" when the public half is not readable. */
    val fingerprint: String,
    /** `ssh-ed25519 AAAA…` line to paste into a git host, or "". */
    val publicKeyLine: String,
    /** Why [ok] is false, or a caution for a usable key. Never contains key material. */
    val problem: String,
) {
    override fun toString(): String = "GitVaultSshKeyInfo(ok=$ok, format=$format, type=$type, encrypted=$encrypted)"

    /** One line for the UI: "ED25519 · OpenSSH · not encrypted · SHA256:…". */
    fun summary(): String {
        if (!ok) return problem
        val parts = mutableListOf<String>()
        parts += if (type.isEmpty()) "key" else if (bits > 0 && type != "ED25519") "$type $bits" else type
        parts += format
        parts += if (encrypted) "passphrase-protected" else "not encrypted"
        if (fingerprint.isNotEmpty()) parts += fingerprint
        return parts.joinToString(" · ")
    }
}

/** A freshly generated key pair. [privateKey] is the only secret; it is not in `toString`. */
class GitVaultGeneratedKey(
    val privateKey: String,
    val publicKeyLine: String,
    val fingerprint: String,
) {
    override fun toString(): String = "GitVaultGeneratedKey($fingerprint)"
}

object GitVaultSshKeys {

    private const val OPENSSH_BEGIN = "-----BEGIN OPENSSH PRIVATE KEY-----"
    private const val OPENSSH_END = "-----END OPENSSH PRIVATE KEY-----"
    private val OPENSSH_MAGIC: ByteArray = "openssh-key-v1".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)

    // ─── inspection ────────────────────────────────────────────────────────────

    fun inspect(text: String): GitVaultSshKeyInfo {
        val t = text.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (t.isEmpty()) return bad("", "There is no key to check yet.")
        val firstLine = t.lineSequence().first().trim()
        if (firstLine.startsWith("PuTTY-User-Key-File-")) {
            return bad(
                "PuTTY",
                "This is a PuTTY .ppk file, which ssh in the sandbox cannot read. Export it from PuTTYgen as an OpenSSH key.",
            )
        }
        if (looksLikePublicKey(firstLine)) {
            return bad("", "This is a PUBLIC key. Paste the private key (the file without .pub).")
        }
        val begin = Regex("-----BEGIN ([A-Z0-9 ]+)-----").find(t)
            ?: return bad("", "This does not look like a private key: there is no -----BEGIN … PRIVATE KEY----- line.")
        val label = begin.groupValues[1]
        if (!t.contains("-----END $label-----")) {
            return bad("", "The key is cut off: the -----END $label----- line is missing.")
        }
        val inner = t.substringAfter(begin.value).substringBefore("-----END $label-----")
        return when (label) {
            "OPENSSH PRIVATE KEY" -> inspectOpenSsh(inner)
            "RSA PRIVATE KEY" -> inspectPem(inner, "PEM (PKCS#1)", "RSA")
            "EC PRIVATE KEY" -> inspectPem(inner, "PEM (SEC1)", "ECDSA")
            "DSA PRIVATE KEY" -> inspectPem(inner, "PEM (PKCS#1)", "DSA")
            "PRIVATE KEY" -> inspectPkcs8(inner)
            "ENCRYPTED PRIVATE KEY" -> GitVaultSshKeyInfo(
                ok = true, format = "PEM (PKCS#8)", type = "", bits = 0, encrypted = true,
                fingerprint = "", publicKeyLine = "", problem = "",
            )
            else ->
                if (label.endsWith("PUBLIC KEY") || label == "CERTIFICATE") {
                    bad("", "This is a public key or certificate, not a private key.")
                } else {
                    bad("", "Unrecognised key type \"$label\".")
                }
        }
    }

    private fun looksLikePublicKey(line: String): Boolean =
        line.startsWith("ssh-ed25519 ") || line.startsWith("ssh-rsa ") || line.startsWith("ssh-dss ") ||
            line.startsWith("ecdsa-sha2-") || line.startsWith("sk-ssh-ed25519") || line.startsWith("sk-ecdsa-")

    private fun bad(format: String, problem: String) = GitVaultSshKeyInfo(
        ok = false, format = format, type = "", bits = 0, encrypted = false,
        fingerprint = "", publicKeyLine = "", problem = problem,
    )

    private fun decodeBase64(inner: String): ByteArray? {
        val compact = inner.filterNot { it.isWhitespace() }
        if (compact.isEmpty()) return null
        return try {
            Base64.getDecoder().decode(compact)
        } catch (_: Exception) {
            null
        }
    }

    private fun inspectOpenSsh(inner: String): GitVaultSshKeyInfo {
        val bytes = decodeBase64(inner)
            ?: return bad("OpenSSH", "The key body is not valid base64. It may have been damaged when it was copied.")
        if (bytes.size < OPENSSH_MAGIC.size || !bytes.copyOfRange(0, OPENSSH_MAGIC.size).contentEquals(OPENSSH_MAGIC)) {
            return bad("OpenSSH", "The key body does not start with the OpenSSH key header.")
        }
        val r = Reader(bytes, OPENSSH_MAGIC.size)
        val cipher = r.string()?.toString(Charsets.US_ASCII)
        r.string() // kdf name
        r.string() // kdf options
        val count = r.uint32()
        val publicBlob = r.string()
        if (cipher == null || count == null || publicBlob == null || count < 1L) {
            return bad("OpenSSH", "The key is truncated or damaged.")
        }
        val keyType = Reader(publicBlob, 0).string()?.toString(Charsets.US_ASCII).orEmpty()
        if (keyType.isEmpty()) return bad("OpenSSH", "The key is truncated or damaged.")
        val encrypted = cipher != "none"
        return GitVaultSshKeyInfo(
            ok = true,
            format = "OpenSSH",
            type = typeLabel(keyType),
            bits = bitsOf(keyType, publicBlob),
            encrypted = encrypted,
            fingerprint = fingerprint(publicBlob),
            publicKeyLine = keyType + " " + Base64.getEncoder().encodeToString(publicBlob),
            problem = "",
        )
    }

    private fun typeLabel(keyType: String): String = when {
        keyType == "ssh-ed25519" -> "ED25519"
        keyType == "ssh-rsa" -> "RSA"
        keyType == "ssh-dss" -> "DSA"
        keyType.startsWith("ecdsa-sha2-") -> "ECDSA"
        keyType.startsWith("sk-") -> "security key"
        else -> keyType
    }

    private fun bitsOf(keyType: String, blob: ByteArray): Int {
        return when {
            keyType == "ssh-ed25519" -> 256
            keyType == "ssh-rsa" -> {
                val r = Reader(blob, 0)
                r.string()
                r.string()
                val n = r.string() ?: return 0
                BigInteger(n).bitLength()
            }
            keyType.endsWith("nistp256") -> 256
            keyType.endsWith("nistp384") -> 384
            keyType.endsWith("nistp521") -> 521
            else -> 0
        }
    }

    /** Traditional PEM: encrypted keys announce it in a `Proc-Type` header line. */
    private fun inspectPem(inner: String, format: String, type: String): GitVaultSshKeyInfo {
        val encrypted = inner.contains("Proc-Type:") && inner.contains("ENCRYPTED")
        if (encrypted) {
            return GitVaultSshKeyInfo(
                ok = true, format = format, type = type, bits = 0, encrypted = true,
                fingerprint = "", publicKeyLine = "", problem = "",
            )
        }
        val der = decodeBase64(inner)
            ?: return bad(format, "The key body is not valid base64. It may have been damaged when it was copied.")
        if (type == "RSA") {
            val ints = derIntegers(der, 3)
            if (ints == null) return bad(format, "The key is truncated or damaged.")
            return rsaInfo(format, ints[1], ints[2])
        }
        return GitVaultSshKeyInfo(
            ok = true, format = format, type = type, bits = 0, encrypted = false,
            fingerprint = "", publicKeyLine = "", problem = "",
        )
    }

    private fun inspectPkcs8(inner: String): GitVaultSshKeyInfo {
        val format = "PEM (PKCS#8)"
        val der = decodeBase64(inner)
            ?: return bad(format, "The key body is not valid base64. It may have been damaged when it was copied.")
        try {
            val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der))
            if (key is RSAPrivateCrtKey) return rsaInfo(format, key.modulus, key.publicExponent)
        } catch (_: Exception) {
            // not RSA
        }
        try {
            KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der))
            return GitVaultSshKeyInfo(
                ok = true, format = format, type = "ECDSA", bits = 0, encrypted = false,
                fingerprint = "", publicKeyLine = "", problem = "",
            )
        } catch (_: Exception) {
            // not EC
        }
        return GitVaultSshKeyInfo(
            ok = true, format = format, type = "", bits = 0, encrypted = false,
            fingerprint = "", publicKeyLine = "",
            problem = "The key type could not be read here; ssh may still accept it.",
        )
    }

    private fun rsaInfo(format: String, modulus: BigInteger, exponent: BigInteger): GitVaultSshKeyInfo {
        val blob = ByteArrayOutputStream()
        writeString(blob, "ssh-rsa".toByteArray(Charsets.US_ASCII))
        writeString(blob, exponent.toByteArray())
        writeString(blob, modulus.toByteArray())
        val bytes = blob.toByteArray()
        val bits = modulus.bitLength()
        return GitVaultSshKeyInfo(
            ok = true,
            format = format,
            type = "RSA",
            bits = bits,
            encrypted = false,
            fingerprint = fingerprint(bytes),
            publicKeyLine = "ssh-rsa " + Base64.getEncoder().encodeToString(bytes),
            problem = if (bits < 2048) "RSA keys under 2048 bits are refused by most git hosts." else "",
        )
    }

    /**
     * The first [count] INTEGERs of a DER `SEQUENCE { INTEGER, INTEGER, … }`
     * (a PKCS#1 RSAPrivateKey starts version, modulus, publicExponent). Null on
     * anything that is not exactly that shape.
     */
    private fun derIntegers(der: ByteArray, count: Int): List<BigInteger>? {
        var pos = 0
        fun length(): Int? {
            if (pos >= der.size) return null
            val first = der[pos++].toInt() and 0xFF
            if (first < 0x80) return first
            val n = first and 0x7F
            if (n == 0 || n > 4 || pos + n > der.size) return null
            var len = 0
            repeat(n) { len = (len shl 8) or (der[pos++].toInt() and 0xFF) }
            return if (len < 0) null else len
        }
        if (der.isEmpty() || (der[pos++].toInt() and 0xFF) != 0x30) return null
        length() ?: return null
        val out = mutableListOf<BigInteger>()
        while (out.size < count) {
            if (pos >= der.size || (der[pos++].toInt() and 0xFF) != 0x02) return null
            val len = length() ?: return null
            if (len == 0 || pos + len > der.size) return null
            out += BigInteger(der.copyOfRange(pos, pos + len))
            pos += len
        }
        return out
    }

    /** `SHA256:` + unpadded base64 of the SHA-256 of the public key blob, as OpenSSH prints it. */
    fun fingerprint(publicBlob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(publicBlob)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    /** Fingerprint of a `type base64 [comment]` public key line, or "" when it is not one. */
    fun fingerprintOfPublicLine(line: String): String {
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 2) return ""
        return try {
            fingerprint(Base64.getDecoder().decode(parts[1]))
        } catch (_: Exception) {
            ""
        }
    }

    // ─── generation ────────────────────────────────────────────────────────────

    /**
     * A new Ed25519 key pair in OpenSSH format, unencrypted (the vault's own
     * encrypted store is what protects it, and a passphrase could not be used by
     * the sandbox anyway). [comment] ends up in the public key line.
     */
    fun generateEd25519(random: SecureRandom, comment: String): GitVaultGeneratedKey {
        val seed = ByteArray(32)
        random.nextBytes(seed)
        val check = ByteArray(4)
        random.nextBytes(check)
        return try {
            ed25519FromSeed(seed, check, comment)
        } finally {
            seed.fill(0)
        }
    }

    /** Deterministic core of [generateEd25519], separated so the format is testable. */
    fun ed25519FromSeed(seed: ByteArray, check: ByteArray, comment: String): GitVaultGeneratedKey {
        require(seed.size == 32) { "seed must be 32 bytes" }
        require(check.size == 4) { "check must be 4 bytes" }
        val cleanComment = comment.filter { it.code in 0x21..0x7E }.take(64)
        val publicKey = ed25519PublicKey(seed)
        val typeName = "ssh-ed25519".toByteArray(Charsets.US_ASCII)

        val publicBlob = ByteArrayOutputStream()
        writeString(publicBlob, typeName)
        writeString(publicBlob, publicKey)
        val publicBytes = publicBlob.toByteArray()

        val secret = ByteArrayOutputStream()
        secret.write(check)
        secret.write(check)
        writeString(secret, typeName)
        writeString(secret, publicKey)
        writeString(secret, seed + publicKey)
        writeString(secret, cleanComment.toByteArray(Charsets.US_ASCII))
        var pad = 1
        while (secret.size() % 8 != 0) secret.write(pad++)

        val out = ByteArrayOutputStream()
        out.write(OPENSSH_MAGIC)
        writeString(out, "none".toByteArray(Charsets.US_ASCII))
        writeString(out, "none".toByteArray(Charsets.US_ASCII))
        writeString(out, ByteArray(0))
        writeUint32(out, 1)
        writeString(out, publicBytes)
        writeString(out, secret.toByteArray())

        val body = Base64.getEncoder().encodeToString(out.toByteArray()).chunked(70).joinToString("\n")
        val line = "ssh-ed25519 " + Base64.getEncoder().encodeToString(publicBytes) +
            if (cleanComment.isEmpty()) "" else " $cleanComment"
        return GitVaultGeneratedKey(
            privateKey = "$OPENSSH_BEGIN\n$body\n$OPENSSH_END\n",
            publicKeyLine = line,
            fingerprint = fingerprint(publicBytes),
        )
    }

    /** The 32-byte Ed25519 public key for a 32-byte seed (RFC 8032). Exposed for the test vectors. */
    fun ed25519PublicKey(seed: ByteArray): ByteArray {
        require(seed.size == 32) { "seed must be 32 bytes" }
        return Ed25519.publicKey(seed)
    }

    // ─── ssh wire helpers ──────────────────────────────────────────────────────

    private fun writeUint32(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeString(out: ByteArrayOutputStream, bytes: ByteArray) {
        writeUint32(out, bytes.size)
        out.write(bytes)
    }

    /** Bounds-checked reader for the ssh `uint32` / `string` encoding. Null means "ran out". */
    private class Reader(private val data: ByteArray, private var pos: Int) {
        fun uint32(): Long? {
            if (pos + 4 > data.size) return null
            val v = ((data[pos].toLong() and 0xFF) shl 24) or
                ((data[pos + 1].toLong() and 0xFF) shl 16) or
                ((data[pos + 2].toLong() and 0xFF) shl 8) or
                (data[pos + 3].toLong() and 0xFF)
            pos += 4
            return v
        }

        fun string(): ByteArray? {
            val len = uint32() ?: return null
            if (len > (data.size - pos).toLong()) return null
            val out = data.copyOfRange(pos, pos + len.toInt())
            pos += len.toInt()
            return out
        }
    }

    // ─── Ed25519 public key derivation (RFC 8032, section 5.1.5) ───────────────

    private object Ed25519 {
        private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        private val D: BigInteger = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
        private val BY: BigInteger = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
        private val BX: BigInteger = recoverX(BY)

        /** The positive (even) x for a given y on the curve; the base point has an even x. */
        private fun recoverX(y: BigInteger): BigInteger {
            val y2 = y.multiply(y).mod(P)
            val num = y2.subtract(BigInteger.ONE).mod(P)
            val den = D.multiply(y2).add(BigInteger.ONE).mod(P)
            val x2 = num.multiply(den.modInverse(P)).mod(P)
            // p = 5 (mod 8): candidate root x2^((p+3)/8), fixed up by sqrt(-1) if needed.
            var x = x2.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P)
            if (x.multiply(x).subtract(x2).mod(P).signum() != 0) {
                val sqrtMinusOne = BigInteger.valueOf(2).modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)
                x = x.multiply(sqrtMinusOne).mod(P)
            }
            if (x.testBit(0)) x = P.subtract(x)
            return x
        }

        /** Affine twisted Edwards addition (a = -1). Complete, so it also doubles. */
        private fun add(x1: BigInteger, y1: BigInteger, x2: BigInteger, y2: BigInteger): Pair<BigInteger, BigInteger> {
            val x1x2 = x1.multiply(x2).mod(P)
            val y1y2 = y1.multiply(y2).mod(P)
            val k = D.multiply(x1x2).mod(P).multiply(y1y2).mod(P)
            val x3 = x1.multiply(y2).add(x2.multiply(y1)).mod(P)
                .multiply(BigInteger.ONE.add(k).mod(P).modInverse(P)).mod(P)
            val y3 = y1y2.add(x1x2).mod(P)
                .multiply(BigInteger.ONE.subtract(k).mod(P).modInverse(P)).mod(P)
            return x3 to y3
        }

        fun publicKey(seed: ByteArray): ByteArray {
            val h = MessageDigest.getInstance("SHA-512").digest(seed)
            val scalarBytes = h.copyOfRange(0, 32)
            h.fill(0)
            scalarBytes[0] = (scalarBytes[0].toInt() and 248).toByte()
            scalarBytes[31] = (scalarBytes[31].toInt() and 127).toByte()
            scalarBytes[31] = (scalarBytes[31].toInt() or 64).toByte()
            val scalar = BigInteger(1, scalarBytes.reversedArray())
            scalarBytes.fill(0)

            var rx = BigInteger.ZERO
            var ry = BigInteger.ONE
            var qx = BX
            var qy = BY
            for (i in 0 until 255) {
                if (scalar.testBit(i)) {
                    val sum = add(rx, ry, qx, qy)
                    rx = sum.first
                    ry = sum.second
                }
                val doubled = add(qx, qy, qx, qy)
                qx = doubled.first
                qy = doubled.second
            }

            val out = ByteArray(32)
            val yBytes = ry.toByteArray() // big-endian, possibly with a sign byte
            var i = yBytes.size - 1
            var o = 0
            while (i >= 0 && o < 32) {
                out[o++] = yBytes[i--]
            }
            if (rx.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
            return out
        }
    }
}
