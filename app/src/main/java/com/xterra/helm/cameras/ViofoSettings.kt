package com.xterra.helm.cameras

import android.util.Log
import java.net.HttpURLConnection
import java.net.URL

/**
 * Viofo A329S WIFIAPP control surface: settings catalog, health probes, and
 * storage format. Command ids and option enums were extracted from the
 * official Viofo app's A329S command map (RobXYZ/viofosync
 * command_map.json) and cross-checked against THIS camera's live cmd=3014
 * dump on 2026-12-31 — only ids the truck's camera actually reports are in
 * the catalog. Wi-Fi commands (3003/3004/3018/3032/3033/8201), mode/reset
 * (3001/3011/3013 — 3013 HANGS the firmware, teejo-media/viofo-a229-tools),
 * and per-channel exposure strings (2005/8220, one reported freeze) are
 * deliberately NOT exposed: breaking the helmnet link or the stream from a
 * settings pane would be self-inflicted.
 */
object ViofoApi {
    private const val TAG = "Helm"

    /** Plain WIFIAPP GET. Blocking — IO threads only. Null on any failure. */
    fun get(ip: String, cmd: Int, par: Int? = null, timeoutMs: Int = 5_000): String? =
        runCatching {
            val u = buildString {
                append("http://").append(ip).append("/?custom=1&cmd=").append(cmd)
                if (par != null) append("&par=").append(par)
            }
            val c = URL(u).openConnection() as HttpURLConnection
            c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
            val body = c.inputStream.bufferedReader().readText()
            c.disconnect()
            body
        }.onFailure { Log.w(TAG, "viofo cmd=$cmd failed: ${it.message}") }.getOrNull()

    fun value(xml: String?): Long? =
        xml?.let { Regex("<Value>(-?\\d+)</Value>").find(it)?.groupValues?.get(1)?.toLongOrNull() }

    fun ok(xml: String?): Boolean =
        xml?.let { Regex("<Status>(-?\\d+)</Status>").find(it)?.groupValues?.get(1) == "0" } == true

    /**
     * cmd=3014 dump → (settingId → current value index). The dump is pairs of
     * <Cmd>/<Status> lines; a few string-typed entries (exposure triples)
     * arrive as nested <Function> blocks — the pair regex skips nothing, and
     * their numeric Status is simply unused by the catalog.
     */
    fun dumpSettings(ip: String): Map<Int, Int>? {
        val xml = get(ip, 3014, timeoutMs = 8_000) ?: return null
        val out = HashMap<Int, Int>()
        Regex("<Cmd>(\\d+)</Cmd>\\s*<Status>(-?\\d+)</Status>").findAll(xml)
            .forEach { m -> out[m.groupValues[1].toInt()] = m.groupValues[2].toInt() }
        return out.takeIf { it.isNotEmpty() }
    }
}

/** One settable camera option: [options] index == the wire `par` value. */
data class CamSetting(val id: Int, val name: String, val group: String, val options: List<String>)

object ViofoCatalog {
    val SETTINGS = listOf(
        CamSetting(8222, "Resolution", "RECORDING", listOf("4K 60fps", "4K P60 + 2K P30", "4K P30 + 2K P30 + 2K P30", "4K 30fps", "4K P30 + 2K P30", "4K 21:9 + 2K 21:9 + 2K 21:9", "2K 60fps", "2K P60 + 2K P30", "2K P30 + 2K P30 + 2K P30", "2K 30fps", "2K P30 + 2K P30", "1080 P30 + 1080 P30 + 1080 P30", "4K 21:9 60fps", "4K P60 21:9 + 2K 21:9", "4K 21:9 30fps", "4K P30 21:9 + 2K 21:9", "4K P60 + 2K P30", "4K P30 + 2K P30", "2K P60 + 2K P30", "2K P30 + 2K P30", "4K P60 21:9 + 2K 21:9", "4K P30 21:9 + 2K 21:9", "1080 P30 + 1080 P30", "1080 P30 + 1080 P30")),
        CamSetting(8200, "Bitrate", "RECORDING", listOf("Low", "Normal", "High", "Maximum")),
        CamSetting(2003, "Loop length", "RECORDING", listOf("1min", "2min", "3min", "5min", "10min")),
        CamSetting(9318, "HDR · front", "RECORDING", listOf("OFF", "ON", "AUTO")),
        CamSetting(9319, "HDR · rear", "RECORDING", listOf("OFF", "ON", "AUTO")),
        CamSetting(9333, "HDR · interior", "RECORDING", listOf("OFF", "ON", "AUTO")),
        CamSetting(9322, "Interior camera", "RECORDING", listOf("OFF", "ON", "ONLY DRIVING", "ONLY PARKING")),
        CamSetting(8203, "IR LEDs (night vision)", "RECORDING", listOf("OFF", "ON", "AUTO")),
        CamSetting(2007, "Microphone", "RECORDING", listOf("OFF", "ON")),
        CamSetting(2011, "G-sensor", "RECORDING", listOf("OFF", "Low", "Medium", "High")),
        CamSetting(8206, "Time-lapse", "RECORDING", listOf("OFF", "Time lapse 1 fps", "Time lapse 2 fps", "Time lapse 3 fps", "Time lapse 5 fps", "Time lapse 10 fps")),
        CamSetting(8205, "Parking mode", "PARKING", listOf("OFF", "OFF", "Hybrid Parking mode", "Hybrid Parking mode", "low power impact detection", "low power impact detection", "Time lapse 1fps (SNV)", "Low Bitrate Recording", "Time lapse 1 fps", "Auto Event Detection", "Time lapse 2 fps", "Time lapse 1fps (SNV)", "Time lapse 3 fps", "Time lapse 1 fps", "Time lapse 5 fps", "Time lapse 2 fps", "Time lapse 10 fps", "Time lapse 3 fps", "Low Bitrate Recording", "Time lapse 5 fps", "Auto Event Detection", "Time lapse 10 fps")),
        CamSetting(8207, "Parking motion detect", "PARKING", listOf("Low", "Medium", "High")),
        CamSetting(8204, "Parking G-sensor", "PARKING", listOf("Low", "Medium", "High")),
        CamSetting(8233, "Parking entry delay", "PARKING", listOf("OFF", "90sec")),
        CamSetting(9320, "Parking HDR", "PARKING", listOf("OFF", "ON")),
        CamSetting(9225, "Parking GPS", "PARKING", listOf("OFF", "ON")),
        CamSetting(8232, "Battery protect timer", "PARKING", listOf("Continuous recording", "30min", "1h", "2h", "3h", "4h", "6h", "8h", "12h", "24h", "48h")),
        CamSetting(9315, "Record to", "STORAGE", listOf("SD", "SSD")),
        CamSetting(9312, "Format reminder", "STORAGE", listOf("OFF", "15 DAYS", "30 DAYS", "60 DAYS")),
        CamSetting(2008, "Date stamp", "STAMPS", listOf("OFF", "ON")),
        CamSetting(8210, "GPS stamp", "STAMPS", listOf("OFF", "Speed + Coordinates", "Speed", "Coordinates")),
        CamSetting(8213, "Model stamp", "STAMPS", listOf("OFF", "ON")),
        CamSetting(9229, "Brand stamp", "STAMPS", listOf("OFF", "ON")),
        CamSetting(9230, "Custom text stamp", "STAMPS", listOf("OFF", "ON")),
        CamSetting(9231, "Plate stamp", "STAMPS", listOf("OFF", "ON")),
        CamSetting(9311, "HDR stamp", "STAMPS", listOf("OFF", "ON")),
        CamSetting(8208, "GPS", "SYSTEM", listOf("OFF", "ON")),
        CamSetting(8209, "Speed unit", "SYSTEM", listOf("MPH", "km/h")),
        CamSetting(8211, "Date format", "SYSTEM", listOf("YY-MM-DD", "MM-DD-YY", "DD-MM-YY")),
        CamSetting(9321, "Clock", "SYSTEM", listOf("24h", "12h")),
        CamSetting(8212, "Time zone", "SYSTEM", listOf("GMT+0", "GMT+1", "GMT+2", "GMT+3", "GMT+3:30", "GMT+4", "GMT+4:30", "GMT+5", "GMT+5:30", "GMT+6", "GMT+6:30", "GMT+7", "GMT+8", "GMT+9", "GMT+9:30", "GMT+10", "GMT+10:30", "GMT+11", "GMT+12", "GMT+13", "GMT-1", "GMT-2", "GMT-2:30", "GMT-3", "GMT-3:30", "GMT-4", "GMT-5", "GMT-6", "GMT-7", "GMT-8", "GMT-9", "GMT-10", "GMT-11", "GMT-12")),
        CamSetting(9323, "Daylight saving", "SYSTEM", listOf("OFF", "ON")),
        CamSetting(8215, "Light frequency", "SYSTEM", listOf("50Hz", "60Hz")),
        CamSetting(8214, "Beep", "SYSTEM", listOf("OFF", "Button Beep Only", "Startup Sound Only", "All On")),
        CamSetting(8053, "Speaker volume", "SYSTEM", listOf("Low", "Medium", "High")),
        CamSetting(9221, "Voice alerts", "SYSTEM", listOf("OFF", "OFF", "ON", "ON", "Only Critical Alerts")),
        CamSetting(9227, "Voice control", "SYSTEM", listOf("OFF", "ON")),
        CamSetting(8250, "Screen saver", "SYSTEM", listOf("3sec", "15sec", "30sec", "1MIN", "3MIN")),
        CamSetting(8223, "Boot delay", "SYSTEM", listOf("OFF", "5sec", "10sec")),
        CamSetting(9224, "LED · front", "SYSTEM", listOf("All Off", "All On", "POWER ONLY")),
        CamSetting(9226, "Parking LED · front", "SYSTEM", listOf("All Off", "All On", "POWER ONLY")),
        CamSetting(9329, "LED · rear", "SYSTEM", listOf("OFF", "ON")),
        CamSetting(8225, "Rotate · interior", "SYSTEM", listOf("OFF", "ON")),
        CamSetting(8226, "Rotate · rear", "SYSTEM", listOf("OFF", "ON")),
        CamSetting(9219, "Mirror · interior", "SYSTEM", listOf("OFF", "ON")),
        CamSetting(9220, "Mirror · rear", "SYSTEM", listOf("OFF", "ON")),
        CamSetting(3008, "Language", "SYSTEM", listOf("简体中文", "繁體中文", "English", "Français", "Español", "Português", "Deutsch", "Italiano", "Русский", "日本語", "Türkçe", "Română", "Polski", "Čeština", "Slovenčina", "العربية", "한국어", "فارسی", "ไทย")),
    )
    val GROUPS = SETTINGS.map { it.group }.distinct()
}
