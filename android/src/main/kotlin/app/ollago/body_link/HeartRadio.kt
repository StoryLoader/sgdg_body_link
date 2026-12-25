package app.ollago.body_link

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.UUID

/** The standard Bluetooth heart rate service. Reconnects by itself until [disconnect]. */
@SuppressLint("MissingPermission")
internal class HeartRadio(private val context: Context, private val send: (Map<String, Any?>) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter?
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private var gatt: BluetoothGatt? = null
    private var wanted: String? = null
    private var scanning = false
    private var tries = 0

    private val power = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            when (i?.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> wanted?.let { open(it) } ?: state("off")
                BluetoothAdapter.STATE_OFF -> {
                    scanning = false
                    close()
                    state("bluetoothOff")
                }
            }
        }
    }

    init {
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(power, filter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(power, filter)
        }
    }

    private fun state(v: String) = main.post { send(mapOf("e" to "state", "v" to v)) }

    private val found = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) {
            val name = r.scanRecord?.deviceName ?: runCatching { r.device.name }.getOrNull()
            main.post { send(mapOf("e" to "device", "id" to r.device.address, "name" to name, "rssi" to r.rssi)) }
        }
    }

    fun scan() {
        val a = adapter
        if (a == null || !a.isEnabled) return Unit.also { state("bluetoothOff") }
        stopScan()
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        a.bluetoothLeScanner?.startScan(listOf(filter), settings, found)
        scanning = true
        main.postDelayed(scanEnd, 30_000)
    }

    private val scanEnd = Runnable { stopScan() }

    fun stopScan() {
        main.removeCallbacks(scanEnd)
        if (!scanning) return
        scanning = false
        runCatching { adapter?.bluetoothLeScanner?.stopScan(found) }
    }

    fun connect(id: String) {
        stopScan()
        wanted = id
        tries = 0
        val a = adapter
        if (a == null || !a.isEnabled) return Unit.also { state("bluetoothOff") }
        open(id)
    }

    /** [patient] waits for the device to come back instead of giving up after a while. */
    private fun open(id: String, patient: Boolean = false) {
        close()
        state("connecting")
        val device: BluetoothDevice = runCatching { adapter?.getRemoteDevice(id) }.getOrNull() ?: return state("off").let { }
        gatt = device.connectGatt(context, patient, callback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun close() {
        gatt?.let { g -> runCatching { g.disconnect() }; runCatching { g.close() } }
        gatt = null
    }

    fun disconnect() {
        wanted = null
        main.removeCallbacksAndMessages(null)
        close()
        state("off")
    }

    fun dispose() {
        wanted = null
        stopScan()
        main.removeCallbacksAndMessages(null)
        close()
        runCatching { context.unregisterReceiver(power) }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, next: Int) {
            if (next == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                main.post { if (g === gatt) g.discoverServices() }
                return
            }
            if (next != BluetoothProfile.STATE_DISCONNECTED) return
            main.post {
                if (g !== gatt) return@post
                close()
                val id = wanted ?: return@post
                state("connecting")
                // Two quick tries, then wait patiently for as long as the hike lasts.
                tries++
                main.postDelayed({ if (wanted == id && gatt == null) open(id, tries > 2) }, if (tries > 2) 4000 else 800)
            }
        }

        /** The watch switched broadcasting on or off while it stayed connected (another app may hold the same link). */
        override fun onServiceChanged(g: BluetoothGatt) {
            main.post { if (g === gatt) g.discoverServices() }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val c = g.getService(SERVICE)?.getCharacteristic(MEASUREMENT)
            val d = c?.getDescriptor(NOTIFY)
            if (c == null || d == null) {
                // Broadcasting was switched off for a moment, or the reading failed: ask again later, never give up.
                main.post {
                    if (g !== gatt) return@post
                    close()
                    val id = wanted ?: return@post
                    state("connecting")
                    main.postDelayed({ if (wanted == id && gatt == null) open(id, true) }, 5000)
                }
                return
            }
            g.setCharacteristicNotification(c, true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(d)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) main.post { if (g === gatt) { tries = 0; state("connected") } }
        }

        @Deprecated("Android 12 and below")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) beat(g, c.value)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) = beat(g, value)

        private fun beat(g: BluetoothGatt, value: ByteArray?) {
            val v = value?.map { it.toInt() and 0xFF } ?: return
            main.post { if (g === gatt) send(mapOf("e" to "beat", "v" to v)) }
        }
    }

    companion object {
        /** Names of the paired watches and bands, the ones connected right now first. */
        fun paired(context: Context): List<String> {
            val bt = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return emptyList()
            val near = bt.getConnectedDevices(BluetoothProfile.GATT).map { it.address }.toSet()
            return bt.adapter?.bondedDevices.orEmpty()
                .filter { it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.WEARABLE || it.name.orEmpty().contains("watch", true) }
                .sortedByDescending { it.address in near }
                .mapNotNull { it.name?.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
        }

        private fun id(short: String) = UUID.fromString("0000$short-0000-1000-8000-00805f9b34fb")
        val SERVICE: UUID = id("180d")
        val MEASUREMENT: UUID = id("2a37")
        val NOTIFY: UUID = id("2902")
    }
}
