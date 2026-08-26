package com.xterra.helm.sdr

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * In-app RTL2832U driver: UsbManager grants the fd, the vendored librtlsdr
 * (libhelmrtl.so) drives the dongle through it. No external driver app, no
 * root, no rtl_tcp hop for the local dongle.
 */
class RtlUsbSource(private val context: Context) : IqSource {
    private var dev = 0L
    private var conn: UsbDeviceConnection? = null

    override var sampleRate = 1_024_000
        private set
    override val connected get() = dev != 0L
    private var directMode = 0
    private var gainTenths: Int? = null

    override suspend fun open() {
        val um = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val dongle = findDongle(um) ?: error("no RTL-SDR dongle on USB")
        if (!um.hasPermission(dongle) && !requestPermission(um, dongle))
            error("USB permission denied for ${dongle.deviceName}")
        val c = um.openDevice(dongle) ?: error("openDevice(${dongle.deviceName}) failed")
        val d = RtlSdrNative.open(c.fileDescriptor)
        if (d == 0L) { c.close(); error("librtlsdr rejected ${dongle.deviceName}") }
        conn = c; dev = d
        var r = RtlSdrNative.setSampleRate(d, sampleRate)
        if (r != 0) android.util.Log.w("HelmRtl", "set_sample_rate failed: $r")
        r = RtlSdrNative.setTunerGainMode(d, 0)  // tuner (R820T) AGC
        if (r != 0) android.util.Log.w("HelmRtl", "set_tuner_gain_mode failed: $r")
        // RTL2832 digital AGC stays OFF: it just rescales the 8-bit output to
        // fill the range, so on an empty channel it amplifies noise to look
        // like signal and hides the true floor from every measurement.
        RtlSdrNative.setAgcMode(d, 0)
        RtlSdrNative.resetBuffer(d)          // mandatory before first read
    }

    override fun setFrequency(hz: Long) {
        if (dev == 0L) return
        val r = RtlSdrNative.setFrequency(dev, hz)
        // librtlsdr leaves the tuner where it was on failure (dev->freq = 0);
        // say so loudly — a silent failure here looks like a dead antenna.
        if (r != 0) android.util.Log.w("HelmRtl", "set_center_freq($hz) failed: $r (device now reports ${RtlSdrNative.getCenterFreq(dev)})")
    }

    override fun setTunerBandwidth(hz: Int) {
        if (dev == 0L) return
        val r = RtlSdrNative.setTunerBandwidth(dev, hz)
        if (r != 0) android.util.Log.w("HelmRtl", "set_tuner_bandwidth($hz) failed: $r")
    }

    override fun reported(): String? = dev.takeIf { it != 0L }?.let {
        "dev: freq=%d rate=%d gain=%.1f".format(RtlSdrNative.getCenterFreq(it),
            RtlSdrNative.getSampleRate(it), RtlSdrNative.getTunerGain(it) / 10f)
    }

    /**
     * Only switch when the mode actually changes. librtlsdr's
     * set_direct_sampling(0) runs r82xx_init — a full register reset to DVB-T
     * TV defaults (wide IF filter, default LNA/mixer gain state) — and only
     * re-applies the centre frequency. Calling it on every retune (as the
     * old tune() did) left the tuner in that reset state: the station still
     * landed at centre, but far weaker than SDRTouch on the same dongle. When
     * we do leave direct sampling, re-apply the sample rate (restores the
     * narrow IF filter + matching RTL2832 IF) and the gain.
     */
    override fun setDirectSampling(mode: Int) {
        if (dev == 0L || mode == directMode) return
        RtlSdrNative.setDirectSampling(dev, mode)
        directMode = mode
        if (mode == 0) {
            RtlSdrNative.setSampleRate(dev, sampleRate)
            setTunerGain(gainTenths)
        }
    }

    override fun setTunerGain(tenthsDb: Int?) {
        if (dev == 0L) return
        gainTenths = tenthsDb
        if (tenthsDb == null) RtlSdrNative.setTunerGainMode(dev, 0)
        else { RtlSdrNative.setTunerGainMode(dev, 1); RtlSdrNative.setTunerGain(dev, tenthsDb) }
    }

    override fun setFreqCorrection(ppm: Int) {
        if (dev != 0L) RtlSdrNative.setFreqCorrection(dev, ppm)
    }

    override fun readFully(buf: ByteArray, n: Int): Boolean {
        val d = dev.takeIf { it != 0L } ?: return false
        var off = 0
        while (off < n) {
            val r = RtlSdrNative.readSync(d, buf, off, n - off)
            if (r <= 0) return false
            off += r
        }
        return true
    }

    override fun close() {
        // librtlsdr must release the interface before the fd goes away.
        if (dev != 0L) { RtlSdrNative.close(dev); dev = 0L }
        conn?.close(); conn = null
    }

    private suspend fun requestPermission(um: UsbManager, device: UsbDevice): Boolean =
        suspendCancellableCoroutine { cont ->
            val action = "com.xterra.helm.USB_PERMISSION"
            val recv = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    context.unregisterReceiver(this)
                    if (cont.isActive) cont.resume(
                        i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
                }
            }
            context.registerReceiver(recv, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
            um.requestPermission(device, PendingIntent.getBroadcast(
                context, 0, Intent(action).setPackage(context.packageName),
                PendingIntent.FLAG_MUTABLE))
            cont.invokeOnCancellation { runCatching { context.unregisterReceiver(recv) } }
        }

    companion object {
        // Realtek default + most-common alternate PID; extend if a dongle
        // shows up in `lsusb` with something else.
        private val IDS = setOf(0x0bda to 0x2838, 0x0bda to 0x2832)

        private fun findDongle(um: UsbManager): UsbDevice? =
            um.deviceList.values.firstOrNull { (it.vendorId to it.productId) in IDS }

        fun donglePresent(context: Context): Boolean =
            findDongle(context.getSystemService(Context.USB_SERVICE) as UsbManager) != null
    }
}
