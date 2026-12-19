// Adapted for Android Use from Muse Gadget Everywhere, Apache-2.0. See NOTICE.
package io.github.yamichi77.musedroid

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import com.chaquo.python.PyObject
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Android BLE peripheral implementing upstream's setup Transport
 * (`send_packets` / `mtu` / `disconnect`). Same service/characteristic UUIDs
 * and advertisement content as the BlueZ server, so the Muse app pairs
 * unchanged. Pairing crypto stays in Python (`SetupController`).
 *
 * Notification pacing differs by necessity: Android requires waiting for
 * `onNotificationSent` before the next notify; BlueZ staggers with sleeps.
 */
@SuppressLint("MissingPermission") // PairActivity guarantees runtime grants before open().
// Deliberately context-free: `active` is a static singleton, so this class
// must never hold ANY Context (even the application one trips StaticFieldLeak
// and pins the field for the process lifetime). Callers pass one per call.
class BleTransport {

    companion object {
        private const val TAG = "BleTransport"
        private val SERVICE_UUID = UUID.fromString("7fdd3d1c-38ea-46cf-8b46-314ecf5f240c")
        private val RX_UUID = UUID.fromString("4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01")
        private val TX_UUID = UUID.fromString("d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c")
        private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val PAIRED_FLAG_COMPANY_ID = 0xFFFF
        private const val DEFAULT_MTU = 23
        private const val NOTIFY_TIMEOUT_S = 5L
        // Only workers wait for another open. Cancellation never waits on GATT or a sender.
        private val openGate = Any()
        private val ownership = Any()
        private var active: BleTransport? = null
    }

    @Volatile private var controller: PyObject? = null
    private val pendingWrites = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
    // A phone can disconnect and reconnect at the same address before a scheduled
    // disconnect or notification wait ends. Keep both operations on the old connection.
    private class Peer(val device: BluetoothDevice, @Volatile var mtu: Int) {
        @Volatile var notifying = false
        @Volatile var notifyLatch: CountDownLatch? = null
        @Volatile var lastNotifyStatus = BluetoothGatt.GATT_FAILURE
    }
    @Volatile private var peer: Peer? = null
    @Volatile private var opened = false

    @Volatile private var closed = false
    private val serviceLatch = CountDownLatch(1)
    private val advertiseLatch = CountDownLatch(1)
    @Volatile private var serviceStatus = -1
    @Volatile private var advertiseStatus = -1
    private val peers = java.util.concurrent.ConcurrentHashMap<String, Int>()

    @Volatile private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var txChar: BluetoothGattCharacteristic? = null
    private val handler = Handler(Looper.getMainLooper())
    @Volatile internal var radioLost = false
        private set
    internal val radioState = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    radioLost = true
                    cancel()
                }
            }
        }
    }

    // -- Transport protocol (called from Python) -------------------------------

    /** Called once by Python so GATT callbacks can reach SetupController. */
    fun attach_controller(controller: PyObject) = synchronized(pendingWrites) {
        synchronized(ownership) {
            check(is_open()) { "setup was cancelled" }
            this.controller = controller
        }
        // Replay writes that arrived between open() and attach (Chaquo import
        // takes seconds; the phone may already be writing).
        while (is_open()) {
            val packet = pendingWrites.poll() ?: break
            try {
                controller.callAttr("on_write", packet)
            } catch (e: Exception) {
                Log.w(TAG, "replay on_write failed")
            }
        }
    }

    fun adapterName(context: Context): String {
        return try {
            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            manager.adapter?.name ?: "unknown"
        } catch (e: SecurityException) {
            "unknown (no permission)"
        }
    }

    fun mtu(): Int = peer?.mtu ?: DEFAULT_MTU
    fun is_open(): Boolean = opened && !closed

    /**
     * Notify one packet; blocks until sent. Per-packet because Chaquopy
     * cannot convert a Python list to java.util.List (TypeError) — the
     * Python adapter loops this instead. Returns false when dropped.
     */
    private fun drop(reason: String): Boolean {
        Log.w(TAG, "send_packet dropped: $reason")
        return false
    }

    @Synchronized fun send_packet(packet: ByteArray): Boolean {
        val target = peer ?: return drop("no bound peer")
        if (!is_open() || packet.size > target.mtu - 3) return drop("transport closed or packet too large")
        val server = gattServer ?: return drop("no server")
        val dev = target.device
        val tx = txChar ?: return drop("no TX char")
        if (!target.notifying) return drop("${packet.size}B, not subscribed")
        val latch = CountDownLatch(1)
        target.lastNotifyStatus = BluetoothGatt.GATT_FAILURE
        target.notifyLatch = latch
        try {
            if (!is_open() || target !== peer || !target.notifying) return drop("peer disconnected")
            @Suppress("DEPRECATION")
            val accepted = if (Build.VERSION.SDK_INT >= 33) {
                server.notifyCharacteristicChanged(dev, tx, false, packet) == BluetoothStatusCodes.SUCCESS
            } else {
                tx.value = packet
                server.notifyCharacteristicChanged(dev, tx, false)
            }
            if (!accepted) return drop("notify rejected")
            if (!latch.await(NOTIFY_TIMEOUT_S, TimeUnit.SECONDS)) {
                shutdown()
                return drop("notify timeout")
            }
            if (!is_open() || target !== peer || target.lastNotifyStatus != BluetoothGatt.GATT_SUCCESS)
                return drop("notify not confirmed")
            return true
        } catch (_: RuntimeException) {
            // Bluetooth or its permission may disappear between the checks and the binder call.
            cancel()
            return drop("notify unavailable")
        } catch (_: InterruptedException) {
            cancel()
            Thread.currentThread().interrupt()
            return drop("notify interrupted")
        } finally {
            target.notifyLatch = null
        }
    }

    fun disconnect(delaySec: Double) {
        val target = peer ?: return
        handler.postDelayed(
            {
                if (peer !== target || !is_open()) return@postDelayed
                try {
                    gattServer?.cancelConnection(target.device)
                } catch (_: RuntimeException) {
                    cancel()
                    Log.w(TAG, "cancelConnection unavailable")
                }
            },
            (delaySec * 1000).toLong(),
        )
    }

    // -- Lifecycle --------------------------------------------------------------

    fun open(context: Context, bleName: String) = synchronized(openGate) {
        check(!closed) { "setup was cancelled" }
        if (opened) return
        synchronized(ownership) { active }?.shutdown()
        // Publish only a fully started server. Until then this worker owns cleanup,
        // including resources returned by Android after a concurrent shutdown.
        var server: BluetoothGattServer? = null
        var radio: BluetoothLeAdvertiser? = null
        try {
            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val adapter: BluetoothAdapter = manager.adapter
                ?: throw IllegalStateException("no Bluetooth adapter")
            if (!adapter.isEnabled) throw IllegalStateException("Bluetooth is off")
            val advertiser = adapter.bluetoothLeAdvertiser
                ?: throw IllegalStateException("BLE advertising not supported")

            val service = android.bluetooth.BluetoothGattService(
                SERVICE_UUID,
                android.bluetooth.BluetoothGattService.SERVICE_TYPE_PRIMARY,
            )
            val rx = BluetoothGattCharacteristic(
                RX_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            )
            val tx = BluetoothGattCharacteristic(
                TX_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ or
                    BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ,
            )
            tx.addDescriptor(
                BluetoothGattDescriptor(
                    CCCD_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ or
                        BluetoothGattDescriptor.PERMISSION_WRITE,
                ),
            )
            service.addCharacteristic(rx)
            service.addCharacteristic(tx)

            // Application context: the framework holds this past our calls,
            // and the caller's Activity may die while we advertise.
            server = manager.openGattServer(context.applicationContext, serverCallback)
                ?: throw IllegalStateException("openGattServer failed")
            check(!closed && server.addService(service)) { "addService failed or cancelled" }

            check(serviceLatch.await(5, TimeUnit.SECONDS) && serviceStatus == BluetoothGatt.GATT_SUCCESS && !closed) {
                "GATT service registration failed or cancelled"
            }
            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .build()
            // Mirror BlueZ: service UUID in the packet, name + paired flag in the
            // scan response. NOTE: apps cannot set a custom advertise name
            // (setName needs BLUETOOTH_PRIVILEGED), so the record carries the
            // adapter's name; the Muse app is expected to scan by service UUID.
            // If it filters by name instead, rename the Chromecast to bleName.
            val data = AdvertiseData.Builder()
                .addServiceUuid(ParcelUuid(SERVICE_UUID))
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .build()
            val scanResponse = AdvertiseData.Builder()
                .setIncludeDeviceName(true)
                .addManufacturerData(PAIRED_FLAG_COMPANY_ID, byteArrayOf(0))
                .build()
            check(!closed) { "setup was cancelled" }
            radio = advertiser
            advertiser.startAdvertising(settings, data, scanResponse, advertiseCallback)
            check(advertiseLatch.await(5, TimeUnit.SECONDS) && advertiseStatus == 0 && !closed) {
                "BLE advertising failed ($advertiseStatus) or cancelled"
            }
            Log.i(TAG, "advertising service for $bleName (record name is the adapter name)")
            synchronized(ownership) {
                check(!closed) { "setup was cancelled" }
                gattServer = server
                this.advertiser = advertiser
                txChar = tx
                opened = true
                active = this
            }
        } catch (e: Exception) {
            shutdown()
            release(radio, server)
            throw e
        }
    }

    // Activity and radio callbacks run on the main thread. Cancel immediately, then
    // let the pairing worker release Android resources in its finally block.
    internal fun cancel() {
        synchronized(ownership) { closed = true }
        advertiseLatch.countDown()
        serviceLatch.countDown()
        peer?.notifyLatch?.countDown()
        handler.removeCallbacksAndMessages(null)
    }

    fun shutdown() {
        cancel()
        val server: BluetoothGattServer?
        val radio: BluetoothLeAdvertiser?
        synchronized(ownership) {
            if (!opened) return
            opened = false
            if (active === this) active = null
            server = gattServer
            radio = advertiser
            gattServer = null
            advertiser = null
            txChar = null
            controller = null
            peer = null
        }
        release(radio, server)
        pendingWrites.clear()
        peers.clear()
    }

    private fun release(radio: BluetoothLeAdvertiser?, server: BluetoothGattServer?) {
        try { radio?.stopAdvertising(advertiseCallback) } catch (_: Exception) {}
        try { server?.close() } catch (_: Exception) {}
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            advertiseStatus = 0
            advertiseLatch.countDown()
        }

        override fun onStartFailure(errorCode: Int) {
            advertiseStatus = errorCode
            advertiseLatch.countDown()
        }
    }

    @Suppress("DEPRECATION")
    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: android.bluetooth.BluetoothGattService) {
            serviceStatus = status
            serviceLatch.countDown()
        }

        override fun onConnectionStateChange(dev: BluetoothDevice, status: Int, newState: Int) {
            if (newState != BluetoothProfile.STATE_DISCONNECTED) return
            synchronized(pendingWrites) {
                peers.remove(dev.address)
                val old = peer ?: return
                if (dev != old.device) return
                peer = null
                old.notifyLatch?.countDown()
                pendingWrites.clear()
                try { controller?.callAttr("on_disconnect") }
                catch (_: Exception) { Log.w(TAG, "on_disconnect failed") }
            }
        }

        private fun bind(dev: BluetoothDevice): Peer? = synchronized(ownership) {
            if (!is_open()) return null
            val current = peer
            if (current != null) return current.takeIf { it.device == dev }
            Peer(dev, peers[dev.address] ?: DEFAULT_MTU).also { peer = it }
        }

        private fun respond(dev: BluetoothDevice, requestId: Int, status: Int, offset: Int, value: ByteArray? = null): Boolean {
            if (!is_open()) return false
            return try {
                gattServer?.sendResponse(dev, requestId, status, offset, value) == true
            } catch (_: RuntimeException) {
                // Losing Bluetooth between a request and its response must not crash the app.
                cancel()
                false
            }
        }

        override fun onCharacteristicWriteRequest(
            dev: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            synchronized(pendingWrites) {
                val accepted = characteristic.uuid == RX_UUID && !preparedWrite && offset == 0 &&
                    value.size in 1..512 && pendingWrites.size < 64 && bind(dev) != null
                val status = if (accepted) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                if (responseNeeded && !respond(dev, requestId, status, offset)) return
                if (!accepted || !is_open()) return
                val ctrl = controller
                if (ctrl == null) pendingWrites.add(value.copyOf())
                else try { ctrl.callAttr("on_write", value) }
                catch (_: Exception) { Log.w(TAG, "on_write failed") }
            }
        }

        override fun onCharacteristicReadRequest(
            dev: BluetoothDevice, requestId: Int, offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            // Pairing replies are notifications, never readable by another peer.
            respond(dev, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset)
        }

        override fun onDescriptorReadRequest(
            dev: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor,
        ) {
            // A client may read the CCCD before subscribing. Reading does not claim the peer.
            if (descriptor.uuid != CCCD_UUID) {
                respond(dev, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset)
                return
            }
            val current = peer
            val value = if (current != null && current.device == dev && current.notifying)
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            if (offset !in 0..value.size) respond(dev, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset)
            else respond(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, value.copyOfRange(offset, value.size))
        }

        override fun onDescriptorWriteRequest(
            dev: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            synchronized(pendingWrites) {
                val enabled = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                val disabled = value.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
                val current = if (descriptor.uuid == CCCD_UUID && !preparedWrite && offset == 0 &&
                    (enabled || disabled)) bind(dev) else null
                if (current != null) current.notifying = enabled
                if (responseNeeded) respond(dev, requestId,
                    if (current != null) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset)
            }
        }

        override fun onNotificationSent(dev: BluetoothDevice, status: Int) {
            val current = peer ?: return
            if (dev != current.device) return
            current.lastNotifyStatus = status
            current.notifyLatch?.countDown()
        }

        override fun onMtuChanged(dev: BluetoothDevice, mtuValue: Int) {
            if (closed) return
            val size = mtuValue.coerceIn(23, 517)
            if (peers.size < 32 || peers.containsKey(dev.address)) peers[dev.address] = size
            peer?.takeIf { it.device == dev }?.mtu = size
        }
    }
}
