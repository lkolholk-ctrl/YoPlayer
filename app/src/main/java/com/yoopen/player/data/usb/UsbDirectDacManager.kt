package com.yoopen.player.data.usb

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import com.yoopen.player.data.logging.PlayerLogBuffer
import com.yoopen.player.data.preferences.UserPreferencesRepository
import com.yoopen.player.di.AppScope
import timber.log.Timber
import java.nio.ByteBuffer
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.pow

data class UsbStreamingAltSetting(
    val iface: UsbInterface,
    val endpoint: UsbEndpoint,
    val altSetting: Int,
    val subframeSize: Int, // 2 = 16-bit, 3 = 24-bit packed, 4 = 32-bit slot
    val bitResolution: Int, // 16, 24, 32
    val maxPacketSize: Int,
    val interval: Int,
    val isPcm: Boolean = true,
    val supportedRates: Set<Int> = emptySet()
)

sealed interface UsbDacState {
    data object Idle : UsbDacState
    data object PermissionRequested : UsbDacState
    data class Connected(
        val deviceName: String,
        val sampleRate: Int,
        val bitDepth: Int,
        val channels: Int
    ) : UsbDacState
    data class Error(val message: String) : UsbDacState
}

data class UsbDacDiagnostics(
    val isConnected: Boolean = false,
    val isExclusiveActive: Boolean = false,
    val isStreaming: Boolean = false,
    val deviceName: String = "No USB DAC",
    val manufacturerName: String = "",
    val vendorId: Int = 0,
    val productId: Int = 0,
    val usbDevicePath: String = "",
    val uacVersion: String = "—",
    val driverEngine: String = "Native USBDEVFS (C++)",
    val usbBusSpeed: String = "—",
    val claimedInterfaces: List<Int> = emptyList(),
    val activeInterfaceId: Int = -1,
    val activeAltSetting: Int = -1,
    val endpointAddress: Int = 0,
    val maxPacketSize: Int = 0,
    val endpointInterval: Int = 0,
    val syncType: String = "—",
    val supportedRates: List<Int> = emptyList(),
    val supportedBitDepths: List<Int> = emptyList(),
    val inputSampleRate: Int = 0,
    val inputBitDepth: Int = 0,
    val inputChannels: Int = 2,
    val outputSampleRate: Int = 0,
    val outputBitDepth: Int = 0,
    val outputSubframeSize: Int = 2,
    val isBitPerfect: Boolean = false,
    val isHardwareVolumeSupported: Boolean = false,
    val isHardwareVolumeActive: Boolean = false,
    val isHardwareUacMode: Boolean = true,
    val volumePercent: Int = 100,
    val volumeDb: Double = 0.0,
    val ioErrorCount: Long = 0L,
    val underrunCount: Long = 0L,
    val microframeFps: Int = 0,
    val isoPacketsPerUrb: Int = 0,
    val numUrbs: Int = 16,
    val ringCapacityBytes: Int = 512 * 1024,
    val ringAvailableBytes: Int = 0,
    val totalSubmittedUrbs: Long = 0L
)

@Singleton
class UsbDirectDacManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferences: UserPreferencesRepository,
    @AppScope private val scope: CoroutineScope,
    private val logBuffer: PlayerLogBuffer
) {
    private val usbManager: UsbManager =
        context.getSystemService(Context.USB_SERVICE) as UsbManager

    private val _dacState = MutableStateFlow<UsbDacState>(UsbDacState.Idle)
    val dacState: StateFlow<UsbDacState> = _dacState.asStateFlow()

    private val _dacVolumePercent = MutableStateFlow(100)
    val dacVolumePercent: StateFlow<Int> = _dacVolumePercent.asStateFlow()

    private val _isHardwareUacMode = MutableStateFlow(true)
    val isHardwareUacMode: StateFlow<Boolean> = _isHardwareUacMode.asStateFlow()

    private val _isHardwareVolumeControlActive = MutableStateFlow(false)
    val isHardwareVolumeControlActive: StateFlow<Boolean> = _isHardwareVolumeControlActive.asStateFlow()

    private val _diagnostics = MutableStateFlow(UsbDacDiagnostics())
    val diagnostics: StateFlow<UsbDacDiagnostics> = _diagnostics.asStateFlow()

    private val dacLock = Any()
    private var activeDevice: UsbDevice? = null
    private var activeConnection: UsbDeviceConnection? = null
    private var activeAudioInterface: UsbInterface? = null
    private var activeEndpoint: UsbEndpoint? = null
    private var activeAltInfo: UsbStreamingAltSetting? = null
    private val claimedAudioInterfaces = mutableListOf<UsbInterface>()
    private val availableAltSettings = mutableListOf<UsbStreamingAltSetting>()
    private var _activeSubframeSize: Int = 2
    val activeSubframeSize: Int
        get() = _activeSubframeSize

    private val _supportedSampleRates = mutableSetOf<Int>()
    val supportedSampleRates: Set<Int>
        get() = _supportedSampleRates

    private var _activeTargetSampleRate: Int = 48000
    val activeTargetSampleRate: Int
        get() = _activeTargetSampleRate

    private var isUac2Device: Boolean = false
    private var lastHardwareSampleRate: Int = -1
    private var lastHardwareSubframeSize: Int = -1
    private var lastInputSampleRate: Int = 48000
    private var lastInputBitDepth: Int = 24
    private var lastInputChannels: Int = 2

    // Real UAC Hardware Feature Unit Volume state (in 1/256 dB units per UAC spec)
    private var hwVolumeSupported: Boolean = false
    private var hwVolumeMasterChannel: Boolean = true
    private var hwVolumeMinRaw: Int = -12288 // -48.0 dB
    private var hwVolumeMaxRaw: Int = 0      // 0.0 dB
    private var hwVolumeResRaw: Int = 256    // 1.0 dB
    private var currentVolumeDb: Double = 0.0

    private var pendingPermissionDeviceName: String? = null
    private var lastPermissionRequestTimeMs: Long = 0L

    // Dual-stream slot allocation for seamless playerA / playerB crossfade
    private val slotLock = Any()
    private val slotOwners = arrayOfNulls<Any>(2)
    private val streamPlaying = BooleanArray(2) { false }

    fun acquireStreamSlot(owner: Any): Int = synchronized(slotLock) {
        if (slotOwners[0] === owner) return 0
        if (slotOwners[1] === owner) return 1
        if (slotOwners[0] == null || !streamPlaying[0]) {
            slotOwners[0] = owner
            return 0
        }
        if (slotOwners[1] == null || !streamPlaying[1]) {
            slotOwners[1] = owner
            return 1
        }
        slotOwners[0] = owner
        return 0
    }

    fun releaseStreamSlot(owner: Any) = synchronized(slotLock) {
        for (i in 0..1) {
            if (slotOwners[i] === owner) {
                streamPlaying[i] = false
                setNativeStreamPaused(i, true)
                safeClearNativeRingBuffer(i)
                slotOwners[i] = null
            }
        }
    }

    fun isOtherStreamActive(streamId: Int): Boolean = synchronized(slotLock) {
        val other = if (streamId == 1) 0 else 1
        return streamPlaying[other] && getNativeRingBufferAvailable(other) > 0
    }

    /**
     * Automatically selects the optimal sample rate for the connected USB DAC:
     * - UAC 2.0: exact Bit-Perfect 1:1 if supported, otherwise clean integer FIR decimation (/2, /4, /8)
     *   or highest supported rate in the same clock family.
     * - UAC 1.0: matches 44.1 kHz or 48 kHz clock family (with integer FIR decimation / cubic resampling).
     */
    fun resolveTargetSampleRate(requestedRate: Int, allowedRates: Set<Int> = _supportedSampleRates): Int {
        val rates = if (allowedRates.isNotEmpty()) allowedRates else _supportedSampleRates
        val isFamily44 = (requestedRate > 0 && requestedRate % 11025 == 0)
        if (!isUac2Device) {
            val preferred = if (isFamily44) 44100 else 48000
            return if (rates.isEmpty() || rates.contains(preferred)) {
                preferred
            } else if (rates.contains(48000)) {
                48000
            } else if (rates.contains(44100)) {
                44100
            } else {
                rates.firstOrNull() ?: preferred
            }
        }

        if (rates.isNotEmpty()) {
            if (rates.contains(requestedRate)) {
                return requestedRate
            }
            if (requestedRate % 2 == 0 && rates.contains(requestedRate / 2)) {
                return requestedRate / 2
            }
            if (requestedRate % 4 == 0 && rates.contains(requestedRate / 4)) {
                return requestedRate / 4
            }
            if (requestedRate % 8 == 0 && rates.contains(requestedRate / 8)) {
                return requestedRate / 8
            }
            if (isFamily44) {
                val family44 = rates.filter { it % 44100 == 0 }
                val best = family44.filter { it >= requestedRate }.minOrNull() ?: family44.maxOrNull()
                if (best != null) return best
            } else {
                val family48 = rates.filter { it % 48000 == 0 }
                val best = family48.filter { it >= requestedRate }.minOrNull() ?: family48.maxOrNull()
                if (best != null) return best
            }
            val lowerOrEqual = rates.filter { it <= requestedRate }.maxOrNull()
            if (lowerOrEqual != null) return lowerOrEqual
            return rates.maxOrNull() ?: 48000
        }

        val ep = activeEndpoint
        val maxPkt = ep?.maxPacketSize ?: 1024
        if (maxPkt < 768 && requestedRate > 48000) {
            return if (isFamily44) 44100 else 48000
        }

        return if (requestedRate < 32000) {
            if (isFamily44) 44100 else 48000
        } else {
            requestedRate
        }
    }

    /**
     * Audiophile Alternate Setting Selection Strategy:
     * 1. Filter to true PCM alternate settings (excluding Native DSD / Raw endpoints).
     * 2. Prefer highest lossless PCM resolution matching input (32-bit for 32/float, 24-bit or 32-bit for 24/16-bit)
     *    so we never truncate 24/32-bit Hi-Res audio down to 16-bit and avoid unnecessary interface resets.
     */
    private fun selectBestAltSetting(targetRate: Int, preferredBitDepth: Int = 24): UsbStreamingAltSetting? {
        if (availableAltSettings.isEmpty()) return null
        val pcmAlts = availableAltSettings.filter { it.isPcm }.ifEmpty { availableAltSettings }
        val matchingRate = pcmAlts.filter {
            it.supportedRates.isEmpty() || it.supportedRates.contains(targetRate)
        }
        val candidates = matchingRate.ifEmpty { pcmAlts }
        return if (preferredBitDepth >= 32) {
            candidates.firstOrNull { it.bitResolution == 32 || it.subframeSize == 4 }
                ?: candidates.firstOrNull { it.bitResolution == 24 || it.subframeSize == 3 }
                ?: candidates.firstOrNull { it.bitResolution == 16 || it.subframeSize == 2 }
                ?: candidates.firstOrNull()
        } else {
            candidates.firstOrNull { it.bitResolution == 24 && it.subframeSize == 3 }
                ?: candidates.firstOrNull { it.bitResolution == 24 }
                ?: candidates.firstOrNull { it.bitResolution == 32 || it.subframeSize == 4 }
                ?: candidates.firstOrNull { it.bitResolution == 16 || it.subframeSize == 2 }
                ?: candidates.firstOrNull()
        }
    }

    private var activeFeatureUnitId: Int = -1
    private var activeAcInterfaceId: Int = 0
    private var activeClockSourceId: Int = -1

    private var isReceiverRegistered = false
    private var isNativeLibLoaded = false
    private var onPausePlayerCallback: (() -> Unit)? = null

    fun setVolumeMode(isHardwareUac: Boolean) {
        _isHardwareUacMode.value = isHardwareUac
        setHardwareVolume(_dacVolumePercent.value)
    }

    val dacVolumeHudVisible = MutableStateFlow(false)
    private var volumeHudJob: kotlinx.coroutines.Job? = null

    fun adjustVolume(deltaPercent: Int): Int {
        val current = _dacVolumePercent.value
        val newVol = (current + deltaPercent).coerceIn(0, 100)
        setHardwareVolume(newVol)
        showVolumeHud()
        return newVol
    }

    fun showVolumeHud() {
        dacVolumeHudVisible.value = true
        volumeHudJob?.cancel()
        volumeHudJob = scope.launch {
            kotlinx.coroutines.delay(1800)
            dacVolumeHudVisible.value = false
        }
    }

    fun setHardwareVolume(volumePercent: Int) {
        val clamped = volumePercent.coerceIn(0, 100)
        _dacVolumePercent.value = clamped

        val db = when {
            clamped == 0 -> -96.0
            clamped == 100 -> 0.0
            else -> -54.0 * (1.0 - clamped / 100.0)
        }
        currentVolumeDb = db

        var appliedInHardware = false
        if (_isHardwareUacMode.value && hwVolumeSupported) {
            synchronized(dacLock) {
                val conn = activeConnection
                if (conn != null && activeFeatureUnitId >= 0) {
                    appliedInHardware = applyUacHardwareVolumeLocked(conn, clamped)
                }
            }
        }

        if (appliedInHardware) {
            // Hardware Feature Unit attenuates in DAC silicon -> keep native PCM stream 100% Bit-Perfect (1.0f)!
            _isHardwareVolumeControlActive.value = true
            setNativeVolumeScale(if (clamped == 0) 0.0f else 1.0f)
        } else {
            // High-precision 64-bit double + TPDF dither digital attenuation in C++ engine
            _isHardwareVolumeControlActive.value = false
            val scale = when {
                clamped == 0 -> 0.0f
                clamped == 100 -> 1.0f
                else -> 10.0.pow(db / 20.0).toFloat().coerceIn(0.0f, 1.0f)
            }
            setNativeVolumeScale(scale)
        }
        refreshDiagnostics()
    }

    private fun probeHardwareVolumeRangeLocked(
        connection: UsbDeviceConnection,
        featureUnitId: Int,
        acInterfaceId: Int,
        isUac2: Boolean
    ) {
        hwVolumeSupported = false
        hwVolumeMasterChannel = true
        hwVolumeMinRaw = -12288
        hwVolumeMaxRaw = 0
        hwVolumeResRaw = 256
        if (featureUnitId < 0) return

        val wIndex = (featureUnitId shl 8) or (acInterfaceId and 0xFF)
        for (channel in intArrayOf(0, 1)) {
            val wValue = (UAC_FU_VOLUME_CONTROL shl 8) or channel
            try {
                if (isUac2) {
                    val buf = ByteArray(16)
                    val len = connection.controlTransfer(0xA1, UAC2_CS_RANGE, wValue, wIndex, buf, buf.size, 150)
                    if (len >= 8) {
                        val minRaw = ((buf[2].toInt() and 0xFF) or (buf[3].toInt() shl 8))
                        val maxRaw = ((buf[4].toInt() and 0xFF) or (buf[5].toInt() shl 8))
                        val resRaw = ((buf[6].toInt() and 0xFF) or ((buf[7].toInt() and 0xFF) shl 8)).coerceAtLeast(1)
                        if (maxRaw > minRaw) {
                            hwVolumeSupported = true
                            hwVolumeMasterChannel = (channel == 0)
                            hwVolumeMinRaw = minRaw
                            hwVolumeMaxRaw = maxRaw
                            hwVolumeResRaw = resRaw
                            logBuffer.logDac("UAC2 HW Volume FU=$featureUnitId ch=$channel: ${minRaw / 256.0}..${maxRaw / 256.0} dB (step ${resRaw / 256.0} dB)")
                            return
                        }
                    }
                } else {
                    val minBuf = ByteArray(2)
                    val maxBuf = ByteArray(2)
                    val resBuf = ByteArray(2)
                    val rMin = connection.controlTransfer(0xA1, UAC_GET_MIN, wValue, wIndex, minBuf, 2, 120)
                    val rMax = connection.controlTransfer(0xA1, UAC_GET_MAX, wValue, wIndex, maxBuf, 2, 120)
                    val rRes = connection.controlTransfer(0xA1, UAC_GET_RES, wValue, wIndex, resBuf, 2, 120)
                    if (rMin == 2 && rMax == 2) {
                        val minRaw = ((minBuf[0].toInt() and 0xFF) or (minBuf[1].toInt() shl 8))
                        val maxRaw = ((maxBuf[0].toInt() and 0xFF) or (maxBuf[1].toInt() shl 8))
                        val resRaw = if (rRes == 2) {
                            ((resBuf[0].toInt() and 0xFF) or ((resBuf[1].toInt() and 0xFF) shl 8)).coerceAtLeast(1)
                        } else 256
                        if (maxRaw > minRaw) {
                            hwVolumeSupported = true
                            hwVolumeMasterChannel = (channel == 0)
                            hwVolumeMinRaw = minRaw
                            hwVolumeMaxRaw = maxRaw
                            hwVolumeResRaw = resRaw
                            logBuffer.logDac("UAC1 HW Volume FU=$featureUnitId ch=$channel: ${minRaw / 256.0}..${maxRaw / 256.0} dB")
                            return
                        }
                    }
                }
            } catch (t: Throwable) {
                Timber.d(t, "HW volume probe failed for FU=%d ch=%d", featureUnitId, channel)
            }
        }
    }

    private fun unmuteFeatureUnitLocked(connection: UsbDeviceConnection) {
        if (activeFeatureUnitId < 0) return
        val wIndex = (activeFeatureUnitId shl 8) or (activeAcInterfaceId and 0xFF)
        val req = if (isUac2Device) UAC2_CS_CUR else UAC_SET_CUR
        val unmuteData = byteArrayOf(0x00)
        var anyOk = false
        for (ch in intArrayOf(0, 1, 2)) {
            val wVal = (UAC_FU_MUTE_CONTROL shl 8) or ch
            val res = runCatching {
                connection.controlTransfer(0x21, req, wVal, wIndex, unmuteData, 1, 100)
            }.getOrDefault(-1)
            if (res >= 0) anyOk = true
        }
        logBuffer.logDac("UAC UNMUTE FU=$activeFeatureUnitId (acIface=$activeAcInterfaceId) -> ${if (anyOk) "OK" else "N/A"}")
    }

    private fun applyUacHardwareVolumeLocked(connection: UsbDeviceConnection, percent: Int): Boolean {
        val wIndex = (activeFeatureUnitId shl 8) or (activeAcInterfaceId and 0xFF)
        val rawTarget = if (percent == 0) {
            hwVolumeMinRaw
        } else if (percent >= 100) {
            hwVolumeMaxRaw
        } else {
            val span = (hwVolumeMaxRaw - hwVolumeMinRaw).coerceAtLeast(256)
            // Keep usable audiophile curve within hardware bounds
            val raw = hwVolumeMinRaw + (span * (percent / 100.0)).toInt()
            val steps = ((raw - hwVolumeMinRaw) / hwVolumeResRaw.coerceAtLeast(1))
            (hwVolumeMinRaw + steps * hwVolumeResRaw.coerceAtLeast(1)).coerceIn(hwVolumeMinRaw, hwVolumeMaxRaw)
        }
        currentVolumeDb = rawTarget / 256.0

        val data = byteArrayOf(
            (rawTarget and 0xFF).toByte(),
            ((rawTarget shr 8) and 0xFF).toByte()
        )
        val req = if (isUac2Device) UAC2_CS_CUR else UAC_SET_CUR
        return try {
            // Ensure unmuted whenever volume > 0
            if (percent > 0) {
                val unmuteData = byteArrayOf(0x00)
                connection.controlTransfer(0x21, req, (UAC_FU_MUTE_CONTROL shl 8) or 0x00, wIndex, unmuteData, 1, 80)
                if (!hwVolumeMasterChannel) {
                    connection.controlTransfer(0x21, req, (UAC_FU_MUTE_CONTROL shl 8) or 0x01, wIndex, unmuteData, 1, 80)
                    connection.controlTransfer(0x21, req, (UAC_FU_MUTE_CONTROL shl 8) or 0x02, wIndex, unmuteData, 1, 80)
                }
            }
            if (hwVolumeMasterChannel) {
                val wVal = (UAC_FU_VOLUME_CONTROL shl 8) or 0x00
                connection.controlTransfer(0x21, req, wVal, wIndex, data, 2, 120) >= 0
            } else {
                val r1 = connection.controlTransfer(0x21, req, (UAC_FU_VOLUME_CONTROL shl 8) or 0x01, wIndex, data, 2, 120)
                val r2 = connection.controlTransfer(0x21, req, (UAC_FU_VOLUME_CONTROL shl 8) or 0x02, wIndex, data, 2, 120)
                r1 >= 0 || r2 >= 0
            }
        } catch (t: Throwable) {
            Timber.w(t, "UAC hardware volume transfer failed")
            false
        }
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "com.yoopen.player.USB_PERMISSION"
        private const val USB_CLASS_AUDIO = UsbConstants.USB_CLASS_AUDIO
        private const val UAC_SET_CUR = 0x01
        private const val UAC_GET_CUR = 0x81
        private const val UAC_GET_MIN = 0x82
        private const val UAC_GET_MAX = 0x83
        private const val UAC_GET_RES = 0x84
        private const val UAC2_CS_CUR = 0x01
        private const val UAC2_CS_RANGE = 0x02
        private const val UAC_FU_MUTE_CONTROL = 0x01
        private const val UAC_FU_VOLUME_CONTROL = 0x02
        private const val SAMPLING_FREQ_CONTROL = 0x01
        private val STANDARD_AUDIOPHILE_RATES = intArrayOf(
            44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000
        )
    }

    private data class ParsedAltFormat(
        val subframeSize: Int,
        val bitResolution: Int,
        val isPcm: Boolean,
        val supportedRates: Set<Int>
    )

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent?.action?.let { action ->
                when (action) {
                    ACTION_USB_PERMISSION -> {
                        synchronized(dacLock) {
                            pendingPermissionDeviceName = null
                            val intentDevice: UsbDevice? = getUsbDeviceFromIntent(intent)
                            val device: UsbDevice? = intentDevice ?: usbManager.deviceList.values.find { isAudioDevice(it) }
                            val granted = intent.getBooleanExtra(
                                UsbManager.EXTRA_PERMISSION_GRANTED,
                                false
                            )
                            if (granted && device != null) {
                                claimAndInitializeDac(device)
                            } else if (device != null && usbManager.hasPermission(device)) {
                                claimAndInitializeDac(device)
                            } else {
                                Timber.w("USB permission denied for device: ${device?.deviceName}")
                                logBuffer.logDac("USB permission denied: ${device?.deviceName}")
                                _dacState.value = UsbDacState.Error("USB permission denied")
                            }
                        }
                    }
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                        val intentDevice: UsbDevice? = getUsbDeviceFromIntent(intent)
                        val device: UsbDevice? = intentDevice ?: usbManager.deviceList.values.find { isAudioDevice(it) }
                        if (device != null && isAudioDevice(device)) {
                            checkAndConnectDac(device)
                        }
                    }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        val device: UsbDevice? = getUsbDeviceFromIntent(intent)
                        val shouldDisconnect = synchronized(dacLock) {
                            device == null || activeDevice == null || device.deviceName == activeDevice?.deviceName
                        }
                        if (shouldDisconnect) {
                            handleDisconnect()
                        }
                    }
                }
            }
        }
    }

    init {
        try {
            System.loadLibrary("usb_dac_native")
            isNativeLibLoaded = true
        } catch (e: Throwable) {
            Timber.w(e, "Could not load usb_dac_native library")
            isNativeLibLoaded = false
        }

        scope.launch {
            preferences.exclusiveUsbAudioEnabledFlow.collect { enabled ->
                if (enabled) {
                    registerReceiverIfNeeded()
                    scanAndConnectAttachedDac()
                } else {
                    handleDisconnect()
                    unregisterReceiverIfNeeded()
                }
            }
        }
    }

    fun setOnPausePlayerCallback(callback: () -> Unit) {
        onPausePlayerCallback = callback
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerReceiverIfNeeded() {
        if (!isReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(ACTION_USB_PERMISSION)
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(usbReceiver, filter)
            }
            isReceiverRegistered = true
        }
    }

    private fun unregisterReceiverIfNeeded() {
        if (isReceiverRegistered) {
            runCatching { context.unregisterReceiver(usbReceiver) }
            isReceiverRegistered = false
        }
    }

    fun scanAndConnectAttachedDac() {
        val deviceList = usbManager.deviceList
        val audioDevice = deviceList.values.firstOrNull { isAudioDevice(it) }
        if (audioDevice != null) {
            checkAndConnectDac(audioDevice)
        }
    }

    /**
     * Called from MainActivity when Android delivers ACTION_USB_DEVICE_ATTACHED
     * (including when user checked "Always open YoPlayer when this USB device is connected").
     */
    fun handleAttachedIntent(intent: Intent) {
        val device = getUsbDeviceFromIntent(intent)
            ?: usbManager.deviceList.values.firstOrNull { isAudioDevice(it) }
        if (device != null && isAudioDevice(device)) {
            logBuffer.logDac("USB attached intent: ${device.productName ?: device.deviceName} (hasPerm=${usbManager.hasPermission(device)})")
            checkAndConnectDac(device)
        }
    }

    /**
     * Force-resets the USB connection and re-claims the attached DAC cleanly.
     */
    fun reconnectDac() {
        scope.launch(Dispatchers.IO) {
            logBuffer.logDac("Manual USB DAC reconnect requested")
            synchronized(dacLock) {
                releaseActiveConnectionLocked()
                _dacState.value = UsbDacState.Idle
            }
            kotlinx.coroutines.delay(150)
            scanAndConnectAttachedDac()
            refreshDiagnostics()
        }
    }

    private fun isAlreadyConnectedLocked(device: UsbDevice): Boolean {
        return activeConnection != null &&
            activeDevice?.deviceName == device.deviceName &&
            _dacState.value is UsbDacState.Connected
    }

    private fun checkAndConnectDac(device: UsbDevice) {
        synchronized(dacLock) {
            if (isAlreadyConnectedLocked(device)) {
                return
            }
            if (usbManager.hasPermission(device)) {
                pendingPermissionDeviceName = null
                claimAndInitializeDac(device)
            } else {
                requestUsbPermissionLocked(device)
            }
        }
    }

    private fun requestUsbPermissionLocked(device: UsbDevice) {
        val now = SystemClock.elapsedRealtime()
        if (pendingPermissionDeviceName == device.deviceName && (now - lastPermissionRequestTimeMs) < 15_000L) {
            return
        }
        pendingPermissionDeviceName = device.deviceName
        lastPermissionRequestTimeMs = now
        _dacState.value = UsbDacState.PermissionRequested
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val intent = Intent(ACTION_USB_PERMISSION).apply {
            setPackage(context.packageName)
        }
        val pendingIntent = PendingIntent.getBroadcast(context, 0, intent, flag)
        usbManager.requestPermission(device, pendingIntent)
    }

    private fun isAudioDevice(device: UsbDevice): Boolean {
        if (device.deviceClass == USB_CLASS_AUDIO) return true
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == USB_CLASS_AUDIO) return true
        }
        return false
    }

    /**
     * Queries UAC 2.0 Clock Source SAMPLE_FREQ_CONTROL RANGE to discover true hardware sample rates.
     */
    private fun queryUac2ClockSampleRates(
        connection: UsbDeviceConnection,
        clockId: Int,
        acInterfaceId: Int
    ): Set<Int> {
        if (clockId < 0) return emptySet()
        val rates = mutableSetOf<Int>()
        try {
            val buf = ByteArray(256)
            val wValue = (SAMPLING_FREQ_CONTROL shl 8) or 0x00
            val wIndex = (clockId shl 8) or (acInterfaceId and 0xFF)
            val len = connection.controlTransfer(
                0xA1, UAC2_CS_RANGE, wValue, wIndex, buf, buf.size, 300
            )
            if (len >= 14) {
                val numSubRanges = (buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8)
                var off = 2
                for (i in 0 until numSubRanges) {
                    if (off + 12 > len) break
                    val dMin = (buf[off].toInt() and 0xFF) or
                        ((buf[off + 1].toInt() and 0xFF) shl 8) or
                        ((buf[off + 2].toInt() and 0xFF) shl 16) or
                        ((buf[off + 3].toInt() and 0xFF) shl 24)
                    val dMax = (buf[off + 4].toInt() and 0xFF) or
                        ((buf[off + 5].toInt() and 0xFF) shl 8) or
                        ((buf[off + 6].toInt() and 0xFF) shl 16) or
                        ((buf[off + 7].toInt() and 0xFF) shl 24)
                    if (dMin in 8000..768000 && dMax >= dMin) {
                        if (dMin == dMax) {
                            rates.add(dMin)
                        } else {
                            for (sr in STANDARD_AUDIOPHILE_RATES) {
                                if (sr in dMin..dMax) rates.add(sr)
                            }
                        }
                    }
                    off += 12
                }
            }
        } catch (t: Throwable) {
            Timber.w(t, "Failed to query UAC2 clock range")
        }
        return rates
    }

    /**
     * Negotiates hardware sample rate on [connection] while the native URB queue is suspended.
     */
    private fun negotiateHardwareSampleRateLocked(
        connection: UsbDeviceConnection,
        selectedAlt: UsbStreamingAltSetting,
        targetRate: Int
    ): Int {
        var verifiedRate = targetRate
        try {
            val epAddress = selectedAlt.endpoint.address
            val targetIface = selectedAlt.iface
            if (!isUac2Device) {
                val data3 = byteArrayOf(
                    (targetRate and 0xFF).toByte(),
                    ((targetRate shr 8) and 0xFF).toByte(),
                    ((targetRate shr 16) and 0xFF).toByte()
                )
                var res = connection.controlTransfer(
                    0x22,
                    UAC_SET_CUR,
                    (SAMPLING_FREQ_CONTROL shl 8) or 0x00,
                    epAddress,
                    data3,
                    data3.size,
                    150
                )
                if (res < 0) {
                    res = connection.controlTransfer(
                        0x21,
                        UAC_SET_CUR,
                        (SAMPLING_FREQ_CONTROL shl 8) or 0x00,
                        targetIface.id,
                        data3,
                        data3.size,
                        150
                    )
                }
                if (res < 0) {
                    val readBuf = ByteArray(3)
                    val getRes = connection.controlTransfer(
                        0xA2,
                        UAC_GET_CUR,
                        (SAMPLING_FREQ_CONTROL shl 8) or 0x00,
                        epAddress,
                        readBuf,
                        readBuf.size,
                        100
                    )
                    if (getRes == 3) {
                        val actual = (readBuf[0].toInt() and 0xFF) or
                            ((readBuf[1].toInt() and 0xFF) shl 8) or
                            ((readBuf[2].toInt() and 0xFF) shl 16)
                        if (actual in 8000..384000) {
                            verifiedRate = actual
                        }
                    }
                }
            } else {
                val data4 = byteArrayOf(
                    (targetRate and 0xFF).toByte(),
                    ((targetRate shr 8) and 0xFF).toByte(),
                    ((targetRate shr 16) and 0xFF).toByte(),
                    ((targetRate shr 24) and 0xFF).toByte()
                )
                val wIndexUac2 = if (activeClockSourceId >= 0) {
                    (activeClockSourceId shl 8) or (activeAcInterfaceId and 0xFF)
                } else {
                    targetIface.id
                }
                var res = connection.controlTransfer(
                    0x21,
                    UAC2_CS_CUR,
                    (SAMPLING_FREQ_CONTROL shl 8) or 0x00,
                    wIndexUac2,
                    data4,
                    data4.size,
                    150
                )
                logBuffer.logDac("UAC2 SET_CUR rate=${targetRate}Hz clk=$activeClockSourceId wIndex=0x${Integer.toHexString(wIndexUac2)} -> res=$res")
                if (res < 0) {
                    val data3 = byteArrayOf(
                        (targetRate and 0xFF).toByte(),
                        ((targetRate shr 8) and 0xFF).toByte(),
                        ((targetRate shr 16) and 0xFF).toByte()
                    )
                    res = connection.controlTransfer(
                        0x22,
                        UAC_SET_CUR,
                        (SAMPLING_FREQ_CONTROL shl 8) or 0x00,
                        epAddress,
                        data3,
                        data3.size,
                        150
                    )
                }
                if (res < 0) {
                    val readBuf = ByteArray(4)
                    val getRes = connection.controlTransfer(
                        0xA1,
                        UAC2_CS_CUR,
                        (SAMPLING_FREQ_CONTROL shl 8) or 0x00,
                        wIndexUac2,
                        readBuf,
                        readBuf.size,
                        100
                    )
                    if (getRes == 4) {
                        val actual = (readBuf[0].toInt() and 0xFF) or
                            ((readBuf[1].toInt() and 0xFF) shl 8) or
                            ((readBuf[2].toInt() and 0xFF) shl 16) or
                            ((readBuf[3].toInt() and 0xFF) shl 24)
                        if (actual in 8000..768000) {
                            verifiedRate = actual
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            Timber.w(e, "Control transfer sample rate error")
        }
        return verifiedRate
    }

    private fun releaseActiveConnectionLocked() {
        if (isNativeLibLoaded) {
            runCatching { stopNativeDac() }
        }
        for (iface in claimedAudioInterfaces) {
            runCatching { activeConnection?.releaseInterface(iface) }
        }
        claimedAudioInterfaces.clear()
        activeAudioInterface?.let { runCatching { activeConnection?.releaseInterface(it) } }
        runCatching { activeConnection?.close() }
        activeDevice = null
        activeConnection = null
        activeAudioInterface = null
        activeEndpoint = null
        activeAltInfo = null
        availableAltSettings.clear()
        _supportedSampleRates.clear()
        hwVolumeSupported = false
        _isHardwareVolumeControlActive.value = false
        lastHardwareSampleRate = -1
        lastHardwareSubframeSize = -1
        _diagnostics.value = UsbDacDiagnostics()
    }

    private fun claimAndInitializeDac(device: UsbDevice) {
        synchronized(dacLock) {
            if (isAlreadyConnectedLocked(device)) {
                return
            }
            if (activeConnection != null) {
                releaseActiveConnectionLocked()
            }

            try {
                val connection = usbManager.openDevice(device)
                    ?: throw IllegalStateException("Could not open USB connection")

                var parsedFeatureUnitId = -1
                var parsedAcInterfaceId = 0
                var parsedClockSourceId = -1
                var parsedAcInterfaceProtocol = 0
                var hasUac2Streaming = false

                // Full UAC 1.0 / UAC 2.0 Audio Control topology maps so we ALWAYS pick the
                // PLAYBACK (Headphones/Speaker) Clock Source & Feature Unit — never the Microphone!
                val usbStreamingInputTerminals = mutableSetOf<Int>()
                val inputTerminalClockSource = mutableMapOf<Int, Int>()      // inputTermId -> bCSourceID
                val outputTerminals = mutableListOf<Triple<Int, Int, Int>>() // (termId, wTermType, bSourceID)
                val outputTerminalClockSource = mutableMapOf<Int, Int>()     // outputTermId -> bCSourceID
                val featureUnitSources = mutableMapOf<Int, Int>()            // fuId -> bSourceID
                val allFeatureUnits = mutableListOf<Int>()
                val allClockSources = mutableListOf<Int>()
                val clockSelectors = mutableMapOf<Int, List<Int>>()          // selectorId -> list of bCSourceIDs
                val unitGenericSources = mutableMapOf<Int, List<Int>>()      // mixer/selector -> list of bSourceIDs
                val altTerminalLinkMap = mutableMapOf<Pair<Int, Int>, Int>() // (ifaceNum, alt) -> bTerminalLink

                // Parse raw USB descriptors directly from kernel connection.rawDescriptors
                val altFormatMap = mutableMapOf<Pair<Int, Int>, ParsedAltFormat>()
                val altIsPcmMap = mutableMapOf<Pair<Int, Int>, Boolean>()
                availableAltSettings.clear()
                _supportedSampleRates.clear()

                val raw = runCatching { connection.rawDescriptors }.getOrNull()
                if (raw != null && raw.size >= 4) {
                    var pos = 0
                    var curIfaceNum = -1
                    var curAltSetting = 0
                    var curIfaceClass = -1
                    var curIfaceSubclass = -1
                    var curIfaceProtocol = 0

                    while (pos + 2 <= raw.size) {
                        val len = raw[pos].toInt() and 0xFF
                        if (len < 2 || pos + len > raw.size) break
                        val dType = raw[pos + 1].toInt() and 0xFF

                        if (dType == 0x04 && len >= 9) { // USB_DT_INTERFACE
                            curIfaceNum = raw[pos + 2].toInt() and 0xFF
                            curAltSetting = raw[pos + 3].toInt() and 0xFF
                            curIfaceClass = raw[pos + 5].toInt() and 0xFF
                            curIfaceSubclass = raw[pos + 6].toInt() and 0xFF
                            curIfaceProtocol = raw[pos + 7].toInt() and 0xFF

                            if (curIfaceClass == USB_CLASS_AUDIO && curIfaceSubclass == 1) {
                                parsedAcInterfaceId = curIfaceNum
                                parsedAcInterfaceProtocol = curIfaceProtocol
                            } else if (curIfaceClass == USB_CLASS_AUDIO && curIfaceSubclass == 2 && curIfaceProtocol == 0x20) {
                                hasUac2Streaming = true
                            }
                        } else if (dType == 0x24 && curIfaceClass == USB_CLASS_AUDIO && len >= 4) { // CS_INTERFACE
                            val dSubtype = raw[pos + 2].toInt() and 0xFF
                            if (curIfaceSubclass == 1) {
                                // Audio Control Interface topology descriptors
                                when (dSubtype) {
                                    0x02 -> { // INPUT_TERMINAL
                                        if (len >= 12) {
                                            val termId = raw[pos + 3].toInt() and 0xFF
                                            val wTermType = (raw[pos + 4].toInt() and 0xFF) or
                                                ((raw[pos + 5].toInt() and 0xFF) shl 8)
                                            if (wTermType == 0x0101) {
                                                usbStreamingInputTerminals.add(termId)
                                            }
                                            if (curIfaceProtocol == 0x20 && len >= 17) {
                                                val cSourceId = raw[pos + 7].toInt() and 0xFF
                                                inputTerminalClockSource[termId] = cSourceId
                                            }
                                        }
                                    }
                                    0x03 -> { // OUTPUT_TERMINAL
                                        if (len >= 9) {
                                            val termId = raw[pos + 3].toInt() and 0xFF
                                            val wTermType = (raw[pos + 4].toInt() and 0xFF) or
                                                ((raw[pos + 5].toInt() and 0xFF) shl 8)
                                            val sourceId = raw[pos + 7].toInt() and 0xFF
                                            outputTerminals.add(Triple(termId, wTermType, sourceId))
                                            if (curIfaceProtocol == 0x20 && len >= 12) {
                                                val cSourceId = raw[pos + 8].toInt() and 0xFF
                                                outputTerminalClockSource[termId] = cSourceId
                                            }
                                        }
                                    }
                                    0x04, 0x05 -> { // MIXER_UNIT / SELECTOR_UNIT
                                        if (len >= 6) {
                                            val unitId = raw[pos + 3].toInt() and 0xFF
                                            val nrInPins = raw[pos + 4].toInt() and 0xFF
                                            val pins = mutableListOf<Int>()
                                            for (p in 0 until nrInPins) {
                                                if (pos + 5 + p < pos + len) {
                                                    pins.add(raw[pos + 5 + p].toInt() and 0xFF)
                                                }
                                            }
                                            unitGenericSources[unitId] = pins
                                        }
                                    }
                                    0x06 -> { // FEATURE_UNIT
                                        if (len >= 5) {
                                            val unitId = raw[pos + 3].toInt() and 0xFF
                                            val sourceId = raw[pos + 4].toInt() and 0xFF
                                            featureUnitSources[unitId] = sourceId
                                            if (!allFeatureUnits.contains(unitId)) {
                                                allFeatureUnits.add(unitId)
                                            }
                                        }
                                    }
                                    0x0A -> { // UAC2 CLOCK_SOURCE
                                        if (len >= 5) {
                                            val clockId = raw[pos + 3].toInt() and 0xFF
                                            if (!allClockSources.contains(clockId)) {
                                                allClockSources.add(clockId)
                                            }
                                        }
                                    }
                                    0x0B -> { // UAC2 CLOCK_SELECTOR
                                        if (len >= 6) {
                                            val selId = raw[pos + 3].toInt() and 0xFF
                                            val nrInPins = raw[pos + 4].toInt() and 0xFF
                                            val pins = mutableListOf<Int>()
                                            for (p in 0 until nrInPins) {
                                                if (pos + 5 + p < pos + len) {
                                                    pins.add(raw[pos + 5 + p].toInt() and 0xFF)
                                                }
                                            }
                                            clockSelectors[selId] = pins
                                        }
                                    }
                                }
                            } else if (curIfaceSubclass == 2) {
                                if (dSubtype == 0x01) {
                                    // AS_GENERAL descriptor: terminal link + PCM format check
                                    if (len >= 4) {
                                        val bTerminalLink = raw[pos + 3].toInt() and 0xFF
                                        altTerminalLinkMap[curIfaceNum to curAltSetting] = bTerminalLink
                                    }
                                    var isPcmAlt = true
                                    if (curIfaceProtocol == 0x20 && len >= 10) {
                                        // UAC 2.0 AS_GENERAL: bFormatType at [5], bmFormats (4 bytes) at [6..9]
                                        val bFormatType = raw[pos + 5].toInt() and 0xFF
                                        val bmFormats = (raw[pos + 6].toInt() and 0xFF) or
                                            ((raw[pos + 7].toInt() and 0xFF) shl 8) or
                                            ((raw[pos + 8].toInt() and 0xFF) shl 16) or
                                            ((raw[pos + 9].toInt() and 0xFF) shl 24)
                                        isPcmAlt = (bFormatType == 1) && ((bmFormats and 0x01) != 0)
                                    } else if (curIfaceProtocol != 0x20 && len >= 7) {
                                        // UAC 1.0 AS_GENERAL: wFormatTag (2 bytes) at [5..6] (0x0001 = PCM)
                                        val wFormatTag = (raw[pos + 5].toInt() and 0xFF) or
                                            ((raw[pos + 6].toInt() and 0xFF) shl 8)
                                        isPcmAlt = (wFormatTag == 0x0001)
                                    }
                                    altIsPcmMap[curIfaceNum to curAltSetting] = isPcmAlt
                                    val existing = altFormatMap[curIfaceNum to curAltSetting]
                                    if (existing != null) {
                                        altFormatMap[curIfaceNum to curAltSetting] = existing.copy(isPcm = isPcmAlt)
                                    }
                                } else if (dSubtype == 0x02 && len >= 6) {
                                    // Audio Streaming FORMAT_TYPE
                                    val formatType = raw[pos + 3].toInt() and 0xFF
                                    if (formatType == 1) { // FORMAT_TYPE_I
                                        var sfSize = 2
                                        var bitRes = 16
                                        val altRates = mutableSetOf<Int>()

                                        if (curIfaceProtocol == 0x20 || len == 6) {
                                            // UAC 2.0 Format Type I Descriptor (6 bytes)
                                            sfSize = (raw[pos + 4].toInt() and 0xFF).coerceIn(1, 4)
                                            bitRes = (raw[pos + 5].toInt() and 0xFF)
                                        } else if (len >= 8) {
                                            // UAC 1.0 Format Type I Descriptor (8 + 3*N bytes)
                                            sfSize = (raw[pos + 5].toInt() and 0xFF).coerceIn(1, 4)
                                            bitRes = (raw[pos + 6].toInt() and 0xFF)
                                            val bSamFreqType = raw[pos + 7].toInt() and 0xFF
                                            if (bSamFreqType == 0 && pos + 13 < pos + len) {
                                                val minRate = (raw[pos + 8].toInt() and 0xFF) or
                                                    ((raw[pos + 9].toInt() and 0xFF) shl 8) or
                                                    ((raw[pos + 10].toInt() and 0xFF) shl 16)
                                                val maxRate = (raw[pos + 11].toInt() and 0xFF) or
                                                    ((raw[pos + 12].toInt() and 0xFF) shl 8) or
                                                    ((raw[pos + 13].toInt() and 0xFF) shl 16)
                                                for (sr in STANDARD_AUDIOPHILE_RATES) {
                                                    if (sr in minRate..maxRate) {
                                                        altRates.add(sr)
                                                        _supportedSampleRates.add(sr)
                                                    }
                                                }
                                            } else if (bSamFreqType > 0) {
                                                for (f in 0 until bSamFreqType) {
                                                    val off = pos + 8 + f * 3
                                                    if (off + 2 < pos + len) {
                                                        val rate = (raw[off].toInt() and 0xFF) or
                                                            ((raw[off + 1].toInt() and 0xFF) shl 8) or
                                                            ((raw[off + 2].toInt() and 0xFF) shl 16)
                                                        if (rate in 8000..768000) {
                                                            altRates.add(rate)
                                                            _supportedSampleRates.add(rate)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        if (sfSize < 2) sfSize = 2
                                        if (bitRes <= 0) bitRes = sfSize * 8
                                        val isPcmAlt = altIsPcmMap[curIfaceNum to curAltSetting] ?: true
                                        altFormatMap[curIfaceNum to curAltSetting] = ParsedAltFormat(
                                            subframeSize = sfSize,
                                            bitResolution = bitRes,
                                            isPcm = isPcmAlt,
                                            supportedRates = altRates
                                        )
                                    }
                                }
                            }
                        }
                        pos += len
                    }
                }

                // Claim all audio interfaces first so kernel audio driver releases the DAC
                claimedAudioInterfaces.clear()
                val claimedInterfaceIds = mutableSetOf<Int>()
                for (i in 0 until device.interfaceCount) {
                    val iface = device.getInterface(i)
                    if (iface.interfaceClass == USB_CLASS_AUDIO && claimedInterfaceIds.add(iface.id)) {
                        try {
                            val claimed = connection.claimInterface(iface, true)
                            if (claimed) {
                                claimedAudioInterfaces.add(iface)
                            }
                        } catch (t: Throwable) {
                            Timber.w(t, "Could not force claim audio interface %d", iface.id)
                        }
                    }
                }

                // Build available streaming alternate settings from Isochronous OUT data endpoints
                for (i in 0 until device.interfaceCount) {
                    val iface = device.getInterface(i)
                    if (iface.interfaceClass == USB_CLASS_AUDIO) {
                        if (iface.interfaceSubclass == 2 && iface.interfaceProtocol == 0x20) {
                            hasUac2Streaming = true
                        }
                        val parsedFmt = altFormatMap[iface.id to iface.alternateSetting]
                        val sfSize = parsedFmt?.subframeSize ?: 2
                        val bitRes = parsedFmt?.bitResolution ?: 16
                        val isPcm = parsedFmt?.isPcm ?: (altIsPcmMap[iface.id to iface.alternateSetting] ?: true)
                        val altRates = parsedFmt?.supportedRates ?: emptySet()

                        for (e in 0 until iface.endpointCount) {
                            val ep = iface.getEndpoint(e)
                            val isIsoOut = ep.direction == UsbConstants.USB_DIR_OUT &&
                                (ep.attributes and UsbConstants.USB_ENDPOINT_XFERTYPE_MASK) == UsbConstants.USB_ENDPOINT_XFER_ISOC
                            val isExplicitFeedback = (ep.attributes and 0x30) == 0x10
                            if (isIsoOut && !isExplicitFeedback && ep.maxPacketSize > 0) {
                                availableAltSettings.add(
                                    UsbStreamingAltSetting(
                                        iface = iface,
                                        endpoint = ep,
                                        altSetting = iface.alternateSetting,
                                        subframeSize = sfSize,
                                        bitResolution = bitRes,
                                        maxPacketSize = ep.maxPacketSize,
                                        interval = ep.interval,
                                        isPcm = isPcm,
                                        supportedRates = altRates
                                    )
                                )
                            }
                        }
                    }
                }

                // Resolve true PLAYBACK Clock Source & Feature Unit by walking UAC topology!
                val playbackTermLink = availableAltSettings.firstNotNullOfOrNull { alt ->
                    altTerminalLinkMap[alt.iface.id to alt.altSetting]
                } ?: usbStreamingInputTerminals.firstOrNull()

                // Walk backwards from Playback Output Terminals (Headphones 0x0302, Speaker 0x0301, Headset 0x0402, etc.)
                // to find the exact Feature Unit attached to the playback path (NOT the microphone capture FU!)
                fun findFeatureUnitOnPlaybackPath(): Int {
                    val playbackOutTerms = outputTerminals
                        .filter { (_, wType, _) -> wType != 0x0101 } // Exclude USB Streaming capture terminals
                        .sortedBy { (_, wType, _) ->
                            when (wType) {
                                0x0302 -> 0 // Headphones
                                0x0402 -> 1 // Headset
                                0x0301 -> 2 // Speaker
                                else -> 3
                            }
                        }
                    for ((_, _, startSource) in playbackOutTerms) {
                        val visited = mutableSetOf<Int>()
                        val queue = ArrayDeque<Int>()
                        queue.add(startSource)
                        var candidateFu = -1
                        var reachedPlaybackInput = false
                        while (queue.isNotEmpty()) {
                            val node = queue.removeFirst()
                            if (!visited.add(node)) continue
                            if (node == playbackTermLink || usbStreamingInputTerminals.contains(node)) {
                                reachedPlaybackInput = true
                            }
                            if (featureUnitSources.containsKey(node)) {
                                if (candidateFu < 0) candidateFu = node
                                queue.add(featureUnitSources[node]!!)
                            } else if (unitGenericSources.containsKey(node)) {
                                unitGenericSources[node]?.forEach { queue.add(it) }
                            }
                        }
                        if (candidateFu >= 0 && reachedPlaybackInput) {
                            return candidateFu
                        }
                    }
                    // Fallback: first Feature Unit whose source is a USB Streaming Input Terminal
                    return featureUnitSources.entries.firstOrNull { (_, src) ->
                        src == playbackTermLink || usbStreamingInputTerminals.contains(src)
                    }?.key ?: allFeatureUnits.firstOrNull() ?: -1
                }

                parsedFeatureUnitId = findFeatureUnitOnPlaybackPath()

                // Resolve Playback Clock Source (following Clock Selector if needed)
                fun resolveClockEntity(entityId: Int?): Int {
                    if (entityId == null || entityId < 0) return -1
                    if (allClockSources.contains(entityId)) return entityId
                    val selectorPins = clockSelectors[entityId]
                    if (!selectorPins.isNullOrEmpty()) {
                        // Try reading active pin from Clock Selector; fallback to pin with widest rate range
                        val buf = ByteArray(1)
                        val wIndex = (entityId shl 8) or (parsedAcInterfaceId and 0xFF)
                        val r = runCatching {
                            connection.controlTransfer(0xA1, UAC2_CS_CUR, (0x01 shl 8), wIndex, buf, 1, 100)
                        }.getOrDefault(-1)
                        val activePinIdx = if (r == 1) ((buf[0].toInt() and 0xFF) - 1) else 0
                        val pinClock = selectorPins.getOrNull(activePinIdx) ?: selectorPins.first()
                        return if (allClockSources.contains(pinClock)) pinClock else selectorPins.first()
                    }
                    return entityId
                }

                val isUac2 = allClockSources.isNotEmpty() || (parsedAcInterfaceProtocol == 0x20) || hasUac2Streaming
                isUac2Device = isUac2
                lastHardwareSampleRate = -1
                lastHardwareSubframeSize = -1

                val linkedClockEntity = playbackTermLink?.let { inputTerminalClockSource[it] }
                    ?: outputTerminals.firstOrNull { it.second != 0x0101 }?.let { outputTerminalClockSource[it.first] }
                parsedClockSourceId = resolveClockEntity(linkedClockEntity)
                if (parsedClockSourceId < 0) {
                    parsedClockSourceId = allClockSources.firstOrNull() ?: -1
                }

                if (isUac2) {
                    var bestClockId = parsedClockSourceId
                    var bestRates = queryUac2ClockSampleRates(connection, bestClockId, parsedAcInterfaceId)

                    // Some UAC2 dongles (e.g. KT02H20) expose multiple clock sources (mic vs playback);
                    // if our first guess returned <= 1 rate, check all clock sources and prefer the linked/widest playback clock.
                    if (bestRates.size <= 1 && allClockSources.size > 1) {
                        for (cid in allClockSources) {
                            if (cid == bestClockId) continue
                            val r = queryUac2ClockSampleRates(connection, cid, parsedAcInterfaceId)
                            if (r.size > bestRates.size) {
                                bestClockId = cid
                                bestRates = r
                            }
                        }
                        parsedClockSourceId = bestClockId
                    }

                    if (bestRates.isNotEmpty()) {
                        _supportedSampleRates.addAll(bestRates)
                    }
                    if (_supportedSampleRates.isEmpty()) {
                        _supportedSampleRates.addAll(listOf(44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000))
                    }
                } else {
                    if (_supportedSampleRates.isEmpty()) {
                        _supportedSampleRates.addAll(listOf(44100, 48000))
                    }
                }

                val maxPkt = availableAltSettings.maxOfOrNull { it.maxPacketSize } ?: 1024
                Timber.i("USB DAC topology: termLink=%s, clock=%d (all=%s), FU=%d (all=%s), rates=%s",
                    playbackTermLink, parsedClockSourceId, allClockSources, parsedFeatureUnitId, allFeatureUnits, _supportedSampleRates.sorted())
                logBuffer.logDac("DAC topology: link=$playbackTermLink, clk=$parsedClockSourceId (all=$allClockSources), FU=$parsedFeatureUnitId (all=$allFeatureUnits)")
                logBuffer.logDac("DAC rates: ${_supportedSampleRates.sorted().joinToString()} (UAC${if (isUac2) 2 else 1}, alts=${availableAltSettings.size}, maxPkt=$maxPkt)")

                val preferredInitialRate = if (_supportedSampleRates.contains(48000)) 48000 else (_supportedSampleRates.firstOrNull() ?: 44100)
                val initialAlt = selectBestAltSetting(preferredInitialRate, preferredBitDepth = 24)

                if (initialAlt != null) {
                    val outInterface = initialAlt.iface
                    val outEndpoint = initialAlt.endpoint
                    _activeSubframeSize = initialAlt.subframeSize.coerceIn(2, 4)

                    activeDevice         = device
                    activeConnection     = connection
                    activeAudioInterface = outInterface
                    activeEndpoint       = outEndpoint
                    activeAltInfo        = initialAlt
                    activeFeatureUnitId  = parsedFeatureUnitId
                    activeAcInterfaceId  = parsedAcInterfaceId
                    activeClockSourceId  = parsedClockSourceId

                    // Probe real UAC1/UAC2 Hardware Feature Unit Volume capabilities BEFORE starting ISO stream
                    probeHardwareVolumeRangeLocked(connection, parsedFeatureUnitId, parsedAcInterfaceId, isUac2)
                    unmuteFeatureUnitLocked(connection)

                    // UAC2 sequence: set clock while alt=0 -> activate target alt -> re-verify clock -> apply volume -> start ISO
                    var verifiedRate = negotiateHardwareSampleRateLocked(connection, initialAlt, preferredInitialRate)
                    try {
                        connection.setInterface(outInterface)
                    } catch (t: Throwable) {
                        Timber.w(t, "Failed to set initial alternate setting ${outInterface.alternateSetting}")
                    }
                    verifiedRate = negotiateHardwareSampleRateLocked(connection, initialAlt, verifiedRate)

                    _activeTargetSampleRate = verifiedRate
                    lastHardwareSampleRate = verifiedRate
                    lastHardwareSubframeSize = _activeSubframeSize
                    lastInputSampleRate = verifiedRate
                    lastInputBitDepth = initialAlt.bitResolution
                    lastInputChannels = 2

                    val dacName = device.productName ?: "USB Audio DAC"
                    _dacState.value = UsbDacState.Connected(
                        deviceName = dacName,
                        sampleRate = verifiedRate,
                        bitDepth = initialAlt.bitResolution,
                        channels = 2
                    )
                    // Apply hardware volume & unmute BEFORE starting ISO URB loop so control transfers never collide with ISO
                    setHardwareVolume(_dacVolumePercent.value)

                    val nativeFd = connection.fileDescriptor
                    if (isNativeLibLoaded) {
                        try {
                            setNativeFormat(verifiedRate, verifiedRate, _activeSubframeSize, 2)
                            initNativeDac(
                                nativeFd,
                                outEndpoint.address,
                                outEndpoint.maxPacketSize,
                                outEndpoint.interval
                            )
                        } catch (t: Throwable) {
                            Timber.w(t, "Native DAC init skipped")
                        }
                    }
                    logBuffer.logDac("DAC connected: $dacName (FD=$nativeFd, UAC${if (isUac2) 2 else 1}, EP=0x${Integer.toHexString(outEndpoint.address)}, alt=${initialAlt.altSetting}, ${initialAlt.bitResolution}-bit/${_activeSubframeSize * 8}b slot, ${verifiedRate}Hz, hwVol=$hwVolumeSupported)")
                    refreshDiagnosticsLocked()
                } else {
                    connection.close()
                    _dacState.value = UsbDacState.Error("Failed to claim USB audio interface")
                }
            } catch (e: Throwable) {
                Timber.e(e, "Error initializing USB DAC")
                _dacState.value = UsbDacState.Error(e.message ?: "DAC init error")
            }
        }
    }

    val isExclusiveActive: Boolean
        get() = _dacState.value is UsbDacState.Connected

    fun setStreamFormatOnly(streamId: Int, sampleRate: Int, channels: Int) {
        if (isNativeLibLoaded) {
            try {
                nativeSetStreamFormat(streamId, sampleRate, channels)
            } catch (_: Throwable) {
            }
        }
    }

    fun configureSampleRateAndFormat(
        sampleRate: Int,
        bitDepth: Int,
        channels: Int,
        streamId: Int = 0
    ) {
        synchronized(dacLock) {
            setStreamFormatOnly(streamId, sampleRate, channels)

            // If the other stream is actively playing (e.g., during crossfade overlap), do NOT interrupt
            // the hardware USB pipe — let the incoming stream automatically resample to the active DAC clock!
            if (isOtherStreamActive(streamId) && lastHardwareSampleRate > 0) {
                return
            }

            val connection = activeConnection ?: return
            val dev = activeDevice ?: return

            lastInputSampleRate = sampleRate
            lastInputBitDepth = bitDepth
            lastInputChannels = channels

            var targetRate = resolveTargetSampleRate(sampleRate)
            val selectedAlt = selectBestAltSetting(targetRate, preferredBitDepth = bitDepth)

            if (selectedAlt != null) {
                if (selectedAlt.supportedRates.isNotEmpty() && !selectedAlt.supportedRates.contains(targetRate)) {
                    targetRate = resolveTargetSampleRate(sampleRate, selectedAlt.supportedRates)
                }

                _activeSubframeSize = selectedAlt.subframeSize.coerceIn(2, 4)
                activeAltInfo = selectedAlt
                val targetIface = selectedAlt.iface

                val rateChanged = (lastHardwareSampleRate != targetRate)
                val sfChanged = (lastHardwareSubframeSize != _activeSubframeSize)
                val ifaceChanged = (activeAudioInterface?.id != targetIface.id ||
                        activeAudioInterface?.alternateSetting != targetIface.alternateSetting)

                if (rateChanged || sfChanged || ifaceChanged) {
                    // Step 1: Completely stop and join the native ISO URB worker thread BEFORE touching
                    // USB interfaces or clock frequency so 0 URBs are in flight in the xHCI kernel driver!
                    if (isNativeLibLoaded) {
                        runCatching {
                            suspendNativeUrbThread()
                            clearNativeRingBuffer(streamId)
                        }
                    }

                    // Step 2: Switch to Alternate Setting 0 on the streaming interface so DAC PLL can re-lock cleanly
                    var alt0: UsbInterface? = null
                    for (i in 0 until dev.interfaceCount) {
                        val candidate = dev.getInterface(i)
                        if (candidate.id == targetIface.id && candidate.alternateSetting == 0) {
                            alt0 = candidate
                            break
                        }
                    }
                    if (alt0 != null) {
                        runCatching { connection.setInterface(alt0) }
                    }

                    // Step 3: Negotiate clock BEFORE activating alt (required by UAC2 spec / KT02H20),
                    // then activate target streaming alternate setting and re-confirm clock + unmute
                    var verifiedRate = negotiateHardwareSampleRateLocked(connection, selectedAlt, targetRate)

                    try {
                        connection.setInterface(targetIface)
                        activeAudioInterface = targetIface
                    } catch (t: Throwable) {
                        Timber.w(t, "Failed to switch alternate setting to %d", selectedAlt.altSetting)
                    }

                    // Step 4: Re-confirm hardware sample rate & unmute Playback Feature Unit before restarting ISO URBs
                    verifiedRate = negotiateHardwareSampleRateLocked(connection, selectedAlt, verifiedRate)
                    unmuteFeatureUnitLocked(connection)
                    if (_isHardwareUacMode.value && hwVolumeSupported) {
                        applyUacHardwareVolumeLocked(connection, _dacVolumePercent.value)
                    }
                    targetRate = verifiedRate
                    _activeTargetSampleRate = targetRate
                    activeEndpoint = selectedAlt.endpoint
                    lastHardwareSampleRate = targetRate
                    lastHardwareSubframeSize = _activeSubframeSize

                    // Step 5: Restart native ISO URB thread cleanly with the new endpoint and clock
                    if (isNativeLibLoaded) {
                        val ep = selectedAlt.endpoint
                        runCatching {
                            setNativeFormat(sampleRate, targetRate, _activeSubframeSize, channels)
                            nativeSetStreamFormat(streamId, sampleRate, channels)
                            initNativeDac(
                                connection.fileDescriptor,
                                ep.address,
                                ep.maxPacketSize,
                                ep.interval
                            )
                            val shouldBePlaying = synchronized(slotLock) { streamPlaying[streamId] }
                            nativeSetPaused(streamId, !shouldBePlaying)
                        }
                    }
                } else {
                    _activeTargetSampleRate = targetRate
                    if (isNativeLibLoaded) {
                        runCatching {
                            setNativeFormat(sampleRate, targetRate, _activeSubframeSize, channels)
                            nativeSetStreamFormat(streamId, sampleRate, channels)
                        }
                    }
                }
            } else {
                _activeTargetSampleRate = targetRate
                if (isNativeLibLoaded) {
                    runCatching {
                        setNativeFormat(sampleRate, targetRate, _activeSubframeSize, channels)
                        nativeSetStreamFormat(streamId, sampleRate, channels)
                    }
                }
            }

            val dacName = dev.productName ?: "USB Audio DAC"
            val outBitDepth = activeAltInfo?.bitResolution ?: (_activeSubframeSize * 8)
            _dacState.value = UsbDacState.Connected(
                deviceName = dacName,
                sampleRate = targetRate,
                bitDepth = outBitDepth,
                channels = channels
            )
            if (sampleRate != targetRate) {
                logBuffer.logDac("DAC configure: $dacName -> ${sampleRate}Hz adapted to ${targetRate}Hz, in=${bitDepth}b -> out=${outBitDepth}b (slot ${_activeSubframeSize * 8}b), ${channels}ch")
            } else {
                logBuffer.logDac("DAC configure: $dacName -> ${targetRate}Hz BIT-PERFECT 1:1, in=${bitDepth}b -> out=${outBitDepth}b (slot ${_activeSubframeSize * 8}b), ${channels}ch")
            }
            refreshDiagnosticsLocked()
        }
    }

    fun refreshDiagnostics() {
        synchronized(dacLock) {
            refreshDiagnosticsLocked()
        }
    }

    private fun refreshDiagnosticsLocked() {
        val dev = activeDevice
        val ep = activeEndpoint
        val alt = activeAltInfo
        val connected = dev != null && activeConnection != null && _dacState.value is UsbDacState.Connected

        if (!connected || dev == null) {
            _diagnostics.value = UsbDacDiagnostics(
                isHardwareUacMode = _isHardwareUacMode.value,
                volumePercent = _dacVolumePercent.value,
                volumeDb = currentVolumeDb
            )
            return
        }

        val telemetry = if (isNativeLibLoaded) {
            runCatching { nativeGetTelemetry() }.getOrNull()
        } else null

        val ioErrors = telemetry?.getOrNull(0) ?: 0L
        val underruns = telemetry?.getOrNull(1) ?: 0L
        val busSpeedCode = (telemetry?.getOrNull(2) ?: 0L).toInt()
        val microFps = (telemetry?.getOrNull(3) ?: 1000L).toInt()
        val pktsPerUrb = (telemetry?.getOrNull(4) ?: 8L).toInt()
        val numUrbs = (telemetry?.getOrNull(5) ?: 16L).toInt()
        val ringCap = (telemetry?.getOrNull(6) ?: (512L * 1024L)).toInt()
        val ringAvail = (telemetry?.getOrNull(7) ?: 0L).toInt()
        val nativeBitPerfect = (telemetry?.getOrNull(10) ?: 0L) == 1L
        val submittedUrbs = telemetry?.getOrNull(11) ?: 0L

        val speedLabel = when (busSpeedCode) {
            2 -> "USB 1.1 Full-Speed (12 Mbps)"
            3 -> "USB 2.0 High-Speed (480 Mbps)"
            5 -> "USB 3.x SuperSpeed (5 Gbps)"
            else -> if ((ep?.maxPacketSize ?: 0) > 1024) "USB 2.0 High-Speed" else "USB Audio Host"
        }

        val syncType = when (((ep?.attributes ?: 0) shr 2) and 0x03) {
            1 -> "Asynchronous"
            2 -> "Adaptive"
            3 -> "Synchronous"
            else -> "Isochronous"
        }

        val isPlayingAny = synchronized(slotLock) { streamPlaying[0] || streamPlaying[1] }
        val pcmBitDepths = availableAltSettings
            .filter { it.isPcm }
            .map { it.bitResolution }
            .distinct()
            .sorted()
            .ifEmpty { listOf(_activeSubframeSize * 8) }

        val outBitDepth = alt?.bitResolution ?: (_activeSubframeSize * 8)
        val ratesMatch = lastInputSampleRate > 0 && lastInputSampleRate == _activeTargetSampleRate
        val bitPerfect = connected && ratesMatch && lastInputChannels == 2 &&
            (nativeBitPerfect || _isHardwareVolumeControlActive.value || _dacVolumePercent.value >= 100)

        _diagnostics.value = UsbDacDiagnostics(
            isConnected = true,
            isExclusiveActive = true,
            isStreaming = isPlayingAny,
            deviceName = dev.productName ?: "USB Audio DAC",
            manufacturerName = dev.manufacturerName ?: "",
            vendorId = dev.vendorId,
            productId = dev.productId,
            usbDevicePath = dev.deviceName,
            uacVersion = if (isUac2Device) "UAC2" else "UAC1",
            driverEngine = "Native USBDEVFS ${if (isUac2Device) "UAC2" else "UAC1"} (C++)",
            usbBusSpeed = speedLabel,
            claimedInterfaces = claimedAudioInterfaces.map { it.id }.distinct().sorted(),
            activeInterfaceId = activeAudioInterface?.id ?: -1,
            activeAltSetting = alt?.altSetting ?: (activeAudioInterface?.alternateSetting ?: -1),
            endpointAddress = ep?.address ?: 0,
            maxPacketSize = ep?.maxPacketSize ?: 0,
            endpointInterval = ep?.interval ?: 0,
            syncType = syncType,
            supportedRates = _supportedSampleRates.sorted(),
            supportedBitDepths = pcmBitDepths,
            inputSampleRate = lastInputSampleRate,
            inputBitDepth = lastInputBitDepth,
            inputChannels = lastInputChannels,
            outputSampleRate = _activeTargetSampleRate,
            outputBitDepth = outBitDepth,
            outputSubframeSize = _activeSubframeSize,
            isBitPerfect = bitPerfect,
            isHardwareVolumeSupported = hwVolumeSupported,
            isHardwareVolumeActive = _isHardwareVolumeControlActive.value,
            isHardwareUacMode = _isHardwareUacMode.value,
            volumePercent = _dacVolumePercent.value,
            volumeDb = currentVolumeDb,
            ioErrorCount = ioErrors,
            underrunCount = underruns,
            microframeFps = microFps,
            isoPacketsPerUrb = pktsPerUrb,
            numUrbs = numUrbs,
            ringCapacityBytes = ringCap,
            ringAvailableBytes = ringAvail,
            totalSubmittedUrbs = submittedUrbs
        )
    }

    fun buildDiagnosticsReport(
        logs: List<com.yoopen.player.data.logging.PlayerLogEntry>,
        currentTrackLabel: String? = null
    ): String {
        refreshDiagnostics()
        val d = _diagnostics.value
        val sb = StringBuilder()
        sb.appendLine("=== YoPlayer USB DAC Diagnostics & Audit ===")
        sb.appendLine("Model       : ${d.deviceName}${if (d.manufacturerName.isNotBlank()) " (${d.manufacturerName})" else ""}")
        sb.appendLine("VID:PID     : %04X:%04X".format(d.vendorId, d.productId))
        sb.appendLine("USB Status  : ${if (d.isExclusiveActive) "ACTIVE (Exclusive)" else "IDLE"}")
        sb.appendLine("Driver      : ${d.driverEngine}")
        sb.appendLine("Protocol    : ${d.uacVersion} | ${d.usbBusSpeed}")
        sb.appendLine("Interfaces  : ${d.claimedInterfaces.joinToString(", ").ifEmpty { "None" }} (Active #${d.activeInterfaceId} Alt ${d.activeAltSetting})")
        sb.appendLine("Endpoint    : 0x%02X | MaxPkt=${d.maxPacketSize}B | Sync=${d.syncType}".format(d.endpointAddress))
        sb.appendLine("Rates       : ${d.supportedRates.joinToString(", ") { formatRateShort(it) }}")
        sb.appendLine("Bit Depths  : ${d.supportedBitDepths.joinToString(" / ")}-bit")
        sb.appendLine()
        sb.appendLine("--- Signal Path ---")
        if (!currentTrackLabel.isNullOrBlank()) sb.appendLine("Track       : $currentTrackLabel")
        sb.appendLine("Stream      : ${if (d.isStreaming) "PLAYING" else "IDLE"}")
        sb.appendLine("Input       : ${d.inputBitDepth}-bit / ${formatRateKhz(d.inputSampleRate)} (${d.inputChannels}ch)")
        sb.appendLine("DAC Output  : ${d.outputBitDepth}-bit (slot ${d.outputSubframeSize * 8}b) / ${formatRateKhz(d.outputSampleRate)}")
        sb.appendLine("Transmission: ${if (d.isBitPerfect) "[✓ BIT-PERFECT]" else "[ADAPTED / DSP]"}")
        val dbStr = String.format(java.util.Locale.US, "%.1f", d.volumeDb)
        sb.appendLine("Volume      : ${d.volumePercent}% ($dbStr dB) | ${if (d.isHardwareVolumeActive) "Hardware UAC FU" else "64-bit Float + TPDF Dither"}")
        sb.appendLine("I/O Errors  : ${d.ioErrorCount} | Underruns: ${d.underrunCount} | URBs: ${d.totalSubmittedUrbs}")
        sb.appendLine("Engine      : ${d.ringCapacityBytes / 1024}KB Lock-Free Ring | ${d.numUrbs} URBs x ${d.isoPacketsPerUrb} pkts @ ${d.microframeFps}Hz")
        sb.appendLine()
        sb.appendLine("--- Recent DAC & Audio Logs ---")
        logs.take(35).forEach { entry ->
            sb.appendLine("[${entry.timestamp}] [${entry.category.tag}] ${entry.message}")
        }
        return sb.toString()
    }

    private fun formatRateShort(hz: Int): String {
        return if (hz % 1000 == 0) "${hz / 1000}k" else String.format(java.util.Locale.US, "%.1fk", hz / 1000.0)
    }

    private fun formatRateKhz(hz: Int): String {
        if (hz <= 0) return "—"
        return String.format(java.util.Locale.US, "%.1f kHz", hz / 1000.0)
    }

    fun handleDisconnect() {
        synchronized(slotLock) {
            streamPlaying[0] = false
            streamPlaying[1] = false
            slotOwners[0] = null
            slotOwners[1] = null
        }
        scope.launch(Dispatchers.Main) {
            onPausePlayerCallback?.invoke()
        }

        synchronized(dacLock) {
            pendingPermissionDeviceName = null
            try {
                releaseActiveConnectionLocked()
            } catch (e: Throwable) {
                Timber.e(e, "Error releasing USB resources")
            } finally {
                logBuffer.logDac("DAC disconnected")
                _dacState.value = UsbDacState.Idle
            }
        }
    }

    fun safeClearNativeRingBuffer(streamId: Int = -1) {
        if (!isNativeLibLoaded) return
        try {
            clearNativeRingBuffer(streamId)
        } catch (_: Throwable) {
        }
    }

    fun getNativePlayedFrames(streamId: Int = 0): Long {
        if (!isNativeLibLoaded) return 0L
        return try {
            nativeGetPlayedFrames(streamId)
        } catch (_: Throwable) {
            0L
        }
    }

    fun getNativeRingBufferAvailable(streamId: Int = 0): Int {
        if (!isNativeLibLoaded) return 0
        return try {
            nativeGetRingBufferAvailable(streamId)
        } catch (_: Throwable) {
            0
        }
    }

    fun setNativeStreamPaused(streamId: Int, paused: Boolean) {
        synchronized(slotLock) {
            if (streamId in 0..1) {
                streamPlaying[streamId] = !paused
            } else {
                streamPlaying[0] = !paused
                streamPlaying[1] = !paused
            }
        }
        if (!isNativeLibLoaded) return
        try {
            nativeSetPaused(streamId, paused)
        } catch (_: Throwable) {
        }
    }

    fun setNativePaused(paused: Boolean) {
        setNativeStreamPaused(-1, paused)
    }

    fun setNativeVolumeScale(scale: Float) {
        if (!isNativeLibLoaded) return
        try {
            nativeSetVolumeScale(scale)
        } catch (_: Throwable) {
        }
    }

    fun setNativeStreamVolume(streamId: Int, scale: Float) {
        if (!isNativeLibLoaded) return
        try {
            nativeSetStreamVolume(streamId, scale)
        } catch (_: Throwable) {
        }
    }

    fun writeBuffer(
        streamId: Int,
        buffer: ByteBuffer,
        pcmEncoding: Int,
        targetBitDepth: Int
    ): Int {
        if (!isNativeLibLoaded || !buffer.hasRemaining()) return 0
        val pos = buffer.position()
        val remaining = buffer.remaining()
        val consumed = if (buffer.isDirect) {
            try {
                nativeWriteDirectBuffer(streamId, buffer, pos, remaining, pcmEncoding, targetBitDepth)
            } catch (_: Throwable) {
                0
            }
        } else if (buffer.hasArray()) {
            try {
                nativeWriteByteArrayFormat(streamId, buffer.array(), buffer.arrayOffset() + pos, remaining, pcmEncoding, targetBitDepth)
            } catch (_: Throwable) {
                0
            }
        } else {
            val chunk = minOf(remaining, 16384)
            val temp = ByteArray(chunk)
            val mark = buffer.position()
            buffer.get(temp, 0, chunk)
            buffer.position(mark)
            try {
                nativeWriteByteArrayFormat(streamId, temp, 0, chunk, pcmEncoding, targetBitDepth)
            } catch (_: Throwable) {
                0
            }
        }
        if (consumed > 0) {
            buffer.position(pos + consumed)
        }
        return consumed
    }

    private fun getUsbDeviceFromIntent(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    // Native JNI bindings
    private external fun nativeGetTelemetry(): LongArray?
    private external fun suspendNativeUrbThread()
    private external fun initNativeDac(fd: Int, epOut: Int, maxPacketSize: Int, epInterval: Int): Boolean
    private external fun setNativeFormat(srcSampleRate: Int, targetSampleRate: Int, bitDepthOrSubframeSize: Int, channels: Int): Boolean
    private external fun nativeSetStreamFormat(streamId: Int, srcSampleRate: Int, srcChannels: Int)
    private external fun stopNativeDac(): Boolean
    private external fun clearNativeRingBuffer(streamId: Int)
    private external fun nativeGetPlayedFrames(streamId: Int): Long
    private external fun nativeGetRingBufferAvailable(streamId: Int): Int
    private external fun nativeSetPaused(streamId: Int, paused: Boolean)
    private external fun nativeSetVolumeScale(scale: Float)
    private external fun nativeSetStreamVolume(streamId: Int, scale: Float)
    private external fun nativeWriteDirectBuffer(
        streamId: Int,
        buffer: ByteBuffer,
        pos: Int,
        len: Int,
        pcmEncoding: Int,
        targetBitDepth: Int
    ): Int
    private external fun nativeWriteByteArrayFormat(
        streamId: Int,
        data: ByteArray,
        offset: Int,
        length: Int,
        pcmEncoding: Int,
        targetBitDepth: Int
    ): Int
}
