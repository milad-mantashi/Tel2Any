package app.tether.linux

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.DBusMemberName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.DBusSigHandler
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.Variant
import java.io.Closeable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@DBusInterfaceName("org.freedesktop.DBus.ObjectManager")
private interface BluezObjectManager : DBusInterface {
    @DBusMemberName("GetManagedObjects")
    fun GetManagedObjects(): Map<DBusPath, Map<String, Map<String, Variant<*>>>>
}

@DBusInterfaceName("org.bluez.Adapter1")
private interface BluezAdapter : DBusInterface {
    fun StartDiscovery()
    fun StopDiscovery()
}

@DBusInterfaceName("org.bluez.Device1")
private interface BluezDevice : DBusInterface {
    fun Connect()
    fun Disconnect()
}

@DBusInterfaceName("org.bluez.GattCharacteristic1")
private interface BluezGattCharacteristic : DBusInterface {
    fun StartNotify()
    fun StopNotify()
    fun WriteValue(value: ByteArray, options: Map<String, Variant<*>>)
}

private fun props(
    objects: Map<DBusPath, Map<String, Map<String, Variant<*>>>>,
    path: String,
    iface: String
): Map<String, Variant<*>>? =
    objects.entries.firstOrNull { it.key.toString() == path }?.value?.get(iface)

private fun value(p: Map<String, Variant<*>>?, key: String): Any? = p?.get(key)?.value

private fun strings(v: Any?): List<String> = when (v) {
    is Array<*> -> v.mapNotNull { it?.toString() }
    is Iterable<*> -> v.mapNotNull { it?.toString() }
    else -> emptyList()
}

/**
 * Connects to the Tether BLE service through BlueZ. The application-level handshake and AES-GCM record layer stay
 * above this adapter. GATT is used on Linux for the portable first milestone; its byte stream is the same as L2CAP.
 */
class BluezGattClient(
    private val log: (String) -> Unit,
    private val bytesReceived: (ByteArray) -> Unit,
    private val onDisconnected: (String) -> Unit,
    private val onReady: (BluezGattClient) -> Unit
) : BytePipe, Closeable {
    override val label = "Bluetooth LE / GATT"
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "tether-bluez").apply { isDaemon = true } }
    private val writes = Executors.newSingleThreadExecutor { r -> Thread(r, "tether-bluez-write").apply { isDaemon = true } }
    private val queued = AtomicInteger()
    override val backlog: Int get() = queued.get()
    @Volatile private var closed = false
    @Volatile private var connection: DBusConnection? = null
    @Volatile private var rx: BluezGattCharacteristic? = null
    @Volatile private var tx: BluezGattCharacteristic? = null
    @Volatile private var devicePath: String? = null
    private var signalHandler: DBusSigHandler<Properties.PropertiesChanged>? = null

    fun connect() {
        executor.execute {
            try {
                connectBlocking()
            } catch (e: Exception) {
                log("Bluetooth connection failed: ${e.message}")
                onDisconnected(e.message ?: "Bluetooth connection failed")
                close()
            }
        }
    }

    private fun connectBlocking() {
        val bus = DBusConnectionBuilder.forSystemBus().build()
        connection = bus
        val manager = bus.getRemoteObject("org.bluez", "/", BluezObjectManager::class.java)
        val objects = manager.GetManagedObjects()
        val adapterPath = objects.entries.firstOrNull { it.value.containsKey("org.bluez.Adapter1") }?.key?.toString()
            ?: error("No BlueZ Bluetooth adapter found")
        val adapter = bus.getRemoteObject("org.bluez", adapterPath, BluezAdapter::class.java)
        log("Scanning for the Tether phone…")
        adapter.StartDiscovery()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
        var phone: String? = null
        while (!closed && System.nanoTime() < deadline && phone == null) {
            val found = manager.GetManagedObjects()
            phone = found.entries.firstNotNullOfOrNull { (path, interfaces) ->
                val p = interfaces["org.bluez.Device1"] ?: return@firstNotNullOfOrNull null
                val uuids = strings(value(p, "UUIDs")).map(String::lowercase)
                if (TETHER_SERVICE in uuids) path.toString() else null
            }
            if (phone == null) Thread.sleep(700)
        }
        if (phone == null) error("Tether phone not found; keep it nearby and show its pairing screen")
        devicePath = phone
        log("Found Tether phone; connecting")
        bus.getRemoteObject("org.bluez", phone, BluezDevice::class.java).Connect()
        var found: Map<DBusPath, Map<String, Map<String, Variant<*>>>> = emptyMap()
        val resolvedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
        while (!closed && System.nanoTime() < resolvedDeadline) {
            found = manager.GetManagedObjects()
            val p = props(found, phone, "org.bluez.Device1")
            if (value(p, "ServicesResolved") == true) break
            Thread.sleep(300)
        }
        if (closed) return
        val service = found.entries.firstOrNull { (path, interfaces) ->
            path.toString().startsWith("$phone/service") &&
                value(interfaces["org.bluez.GattService1"], "UUID")?.toString()?.equals(TETHER_SERVICE, true) == true
        }?.key?.toString() ?: error("Tether GATT service was not resolved by BlueZ")
        val rxPath = findCharacteristic(found, service, RX_UUID) ?: error("Tether RX characteristic not found")
        val txPath = findCharacteristic(found, service, TX_UUID) ?: error("Tether TX characteristic not found")
        rx = bus.getRemoteObject("org.bluez", rxPath, BluezGattCharacteristic::class.java)
        tx = bus.getRemoteObject("org.bluez", txPath, BluezGattCharacteristic::class.java)

        val handler = DBusSigHandler<Properties.PropertiesChanged> { signal ->
            if (signal.path.toString() == txPath && signal.interfaceName == "org.bluez.GattCharacteristic1") {
                val bytes = signal.propertiesChanged["Value"]?.value
                when (bytes) {
                    is ByteArray -> bytesReceived(bytes)
                    is List<*> -> bytesReceived(bytes.mapNotNull { item -> (item as? Number)?.toByte() }.toByteArray())
                }
            }
        }
        signalHandler = handler
        bus.addSigHandler(Properties.PropertiesChanged::class.java, "org.bluez", handler)
        tx?.StartNotify()
        runCatching { adapter.StopDiscovery() }
        log("Bluetooth link ready (GATT)")
        onReady(this)
    }

    private fun findCharacteristic(
        objects: Map<DBusPath, Map<String, Map<String, Variant<*>>>>,
        service: String,
        uuid: String
    ): String? = objects.entries.firstOrNull { (path, interfaces) ->
        path.toString().startsWith("$service/char") &&
            value(interfaces["org.bluez.GattCharacteristic1"], "UUID")?.toString()?.equals(uuid, true) == true
    }?.key?.toString()

    override fun write(bytes: ByteArray) {
        if (closed || bytes.isEmpty()) return
        queued.addAndGet(bytes.size)
        writes.execute {
            try {
                var offset = 0
                while (offset < bytes.size && !closed) {
                    val end = minOf(offset + 20, bytes.size)
                    val chunk = bytes.copyOfRange(offset, end)
                    val options = mapOf("type" to Variant("command"))
                    rx?.WriteValue(chunk, options) ?: error("Bluetooth RX is not ready")
                    offset = end
                    queued.addAndGet(-chunk.size)
                }
            } catch (e: Exception) {
                queued.set(0)
                log("Bluetooth write failed: ${e.message}")
                onDisconnected(e.message ?: "Bluetooth write failed")
                close()
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { tx?.StopNotify() }
        devicePath?.let { path -> runCatching { connection?.getRemoteObject("org.bluez", path, BluezDevice::class.java)?.Disconnect() } }
        signalHandler?.let { handler ->
            runCatching { connection?.removeSigHandler(Properties.PropertiesChanged::class.java, "org.bluez", handler) }
        }
        rx = null; tx = null
        runCatching { connection?.disconnect() }
        connection = null
        writes.shutdownNow()
        executor.shutdownNow()
    }


    companion object {
        const val TETHER_SERVICE = "5abf5c3c-2bf1-4b1c-9e8e-5d153f835bd5"
        const val RX_UUID = "214e1cd9-f397-4a0f-bb6c-ed1d8c7a38a5"
        const val TX_UUID = "7ba52139-0888-4234-a49d-0271e0f2a647"
    }
}
