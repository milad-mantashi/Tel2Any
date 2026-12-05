package app.tether.linux

import app.tether.core.PairingCode
import app.tether.core.P256
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.KeyFactory
import java.security.KeyPair
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Properties

/** Local client identity and paired Master key. The private key file is restricted to the current Unix user. */
class IdentityStore(
    private val file: Path = Path.of(
        System.getenv("XDG_CONFIG_HOME")?.takeIf(String::isNotBlank)
            ?: Path.of(System.getProperty("user.home"), ".config").toString(),
        "tether-linux", "identity.properties"
    )
) {
    @Volatile var pairCode: PairingCode? = null
        private set
    @Volatile var peerName: String? = null
        private set

    @Volatile var keyPair: KeyPair = loadOrCreate()

    @Synchronized
    fun pair(code: PairingCode) {
        pairCode = code
        peerName = code.deviceName
        save()
    }

    @Synchronized
    fun paired(peerKey: ByteArray, name: String) {
        pairCode = null
        peerName = name
        val p = read()
        pairCode = null
        p.remove("pendingPairCode")
        p.setProperty("peerKey", Base64.getEncoder().encodeToString(peerKey))
        p.setProperty("peerName", name)
        write(p)
    }

    val peerKey: ByteArray?
        get() = read().getProperty("peerKey")?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }

    private fun loadOrCreate(): KeyPair {
        val p = read()
        val priv = p.getProperty("privateKey")
        val pub = p.getProperty("publicKey")
        if (priv != null && pub != null) {
            runCatching {
                val f = KeyFactory.getInstance("EC")
                return KeyPair(
                    f.generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(pub))),
                    f.generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(priv)))
                ).also { peerName = p.getProperty("peerName") }
            }
        }
        return P256.generate().also { kp ->
            val next = read()
            next.setProperty("privateKey", Base64.getEncoder().encodeToString(kp.private.encoded))
            next.setProperty("publicKey", Base64.getEncoder().encodeToString(kp.public.encoded))
            write(next)
            peerName = next.getProperty("peerName")
        }
    }

    private fun save() {
        val p = read()
        pairCode?.let { p.setProperty("pendingPairCode", it.encode()) }
        peerName?.let { p.setProperty("peerName", it) }
        write(p)
    }

    private fun read(): Properties = Properties().also { p ->
        if (Files.isRegularFile(file)) runCatching { Files.newInputStream(file).use(p::load) }
        if (pairCode == null) p.getProperty("pendingPairCode")?.let { pairCode = PairingCode.parse(it) }
    }

    private fun write(p: Properties) {
        Files.createDirectories(file.parent)
        val tmp = Files.createTempFile(file.parent, "identity-", ".tmp")
        try {
            Files.newOutputStream(tmp).use { p.store(it, "Tether Linux identity") }
            runCatching {
                Files.setPosixFilePermissions(tmp, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            runCatching {
                Files.setPosixFilePermissions(file, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}
