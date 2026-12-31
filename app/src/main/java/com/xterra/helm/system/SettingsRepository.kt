package com.xterra.helm.system

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** User-editable configuration, persisted via DataStore. */
data class HelmSettings(
    // Unraid backup target (SCP/SFTP over SSH).
    val scpHost: String = "192.168.1.36",
    val scpPort: Int = 22,
    val scpUser: String = "",
    val scpPass: String = "",
    val scpPath: String = "/mnt/user/helm",
    // Nav zoom presets — tap to jump, long-press to overwrite with the
    // current zoom. Defaults: overview / cruising / trail.
    val navZooms: List<Double> = listOf(12.0, 14.0, 16.0),
    // Last pane layout (Widget enum names; "" = no right pane).
    val paneLeft: String = "MAP",
    val paneRight: String = "MEDIA",
    val paneSplit: Float = 0.55f,
    // Mirror the reverse-overlay image (true rear-view-mirror sense). The
    // Viofo records the rear un-mirrored; flip to taste on first drive.
    val revMirror: Boolean = true,
    // Backup-guide overlay on the rear camera (cameras/GuideLines.kt). All
    // values are % of the video frame, so the guides stretch with the image
    // between half-pane / full-pane / reverse overlay. Curvature bows the
    // rails outward (+) to match the wide-angle lens; offset shifts the whole
    // trapezoid sideways (+ = right in the unmirrored image) for an off-center
    // camera mount. Calibrate once against cones behind the truck.
    val revGuide: Boolean = true,
    val revGuideBottomPct: Int = 70,
    val revGuideTopPct: Int = 30,
    val revGuideHeightPct: Int = 45,
    val revGuideOffsetPct: Int = 0,
    val revGuideCurvePct: Int = 0,
    // Cold-start backup cam: no reverse-lamp wire on this truck, so at app
    // start the left pane shows the rear camera until the truck first passes
    // 10 mph (backing out of a spot is the usual first move).
    val startupRearCam: Boolean = true,
    // Network: the head unit's own AP (camera net) + the 5 GHz BSSID of
    // lavalink to pin the STA to (same-channel concurrency keeps the AP on
    // 5 GHz only while the STA is).
    val hotspotSsid: String = "helmnet",
    val hotspotPass: String = "changeme",         // set a strong AP password in Settings
    val staBssid: String = "",                     // your 5 GHz router BSSID (Settings)
    // Renogy BT-2 module on the smart battery's UP port.
    val renogyMac: String = "",                    // your Renogy BLE MAC (nRF Connect)
    // Inclinometer ZERO: the gravity vector (device frame, "x,y,z") captured
    // parked on level ground. Empty = never calibrated.
    val tiltCal: String = "",
    // Axis sense for this mount. Defaults = inverted on both, validated
    // against real terrain on the 2026-07-18 drive; toggles live in the
    // settings pane for if the unit is ever remounted.
    val tiltInvertRoll: Boolean = true,
    val tiltInvertPitch: Boolean = true,
    // Starlink plan: monthly data cap in GB (0 = no cap shown) and the billing
    // cycle reset day-of-month. Usage itself is integrated from the dish
    // locally (NetRepository); these just supply the denominator + reset date.
    val starlinkCapGb: Float = 100f,
    val starlinkAnchorDay: Int = 24,
    // VNC guard: auto-disconnect droidVNC-NG clients older than [vncTimeoutMin]
    // minutes so a forgotten remote-screen session can't drain Starlink 24/7.
    val vncGuard: Boolean = true,
    val vncTimeoutMin: Int = 5,
    // RTL-SDR crystal correction in ppm, measured by the SDR pane's AUTO.
    val sdrPpm: Int = 0,
    // RPM-compensated volume, RELATIVE model (owner spec 2026-12-04 v2):
    // whatever volume the operator sets manually is the anchor; the system
    // only adds a boost that scales 0 → [rpmVolBoostPct] between
    // [rpmVolLowRpm] and [rpmVolHighRpm]. The absolute-set-point v1 kept
    // overriding the operator's level — exactly backwards (media/RpmVolume.kt).
    val rpmVolEnabled: Boolean = true,
    val rpmVolLowRpm: Int = 700,
    val rpmVolHighRpm: Int = 2000,
    val rpmVolBoostPct: Int = 20,
    // Offline places index (Overture) — the coverage area the workstation
    // sync script should extract and push. Values match tools/places/
    // build_places_db.py regions: OREGON | OR_WA_ID | US_CA.
    val placesRegion: String = "US_CA",
    // Live broadcast (cameras/StreamCaster.kt): push a camera feed to an
    // external RTMP (YouTube) or RTSP ingest over Starlink. castUrl carries
    // the stream key — treat like a password, never log it. Sources:
    // FRONT|INTERIOR|REAR|COMPOSITE (dashcam; COMPOSITE is the camera's own
    // 3-view layout) or THERMAL (USB UVC). The dashcam serves ONE live RTSP
    // stream (channel picked by cmd 3028), so main+pip can't both be dashcam
    // channels — that's what COMPOSITE is for. castRes = output height
    // (480/720/1080); 0 = passthrough copy (H.264 remux, no CPU encode —
    // only valid without PiP). COPY is the default because the dashcam's
    // live feed is 640×360 in stock firmware, full stop — transcoding it
    // up buys nothing. The camera also serves exactly ONE RTSP client, so
    // broadcasting and the in-dash live view are mutually exclusive.
    val castOn: Boolean = false,
    val castUrl: String = "",
    val castMain: String = "FRONT",
    val castPip: String = "THERMAL",
    val castPipOn: Boolean = false,
    val castRes: Int = 0,
    // Last GPS fix ("lat,lon"), written by GpsRepository after real movement.
    // The map opens its camera here on cold start, so it renders tiles for
    // where the truck actually is (ambient-cached) instead of streaming a
    // hardcoded default town over Starlink. "" = no fix ever stored.
    val lastFix: String = "",
)

// A power cut mid-write tore helm_usage.preferences_pb (2026-08-26) and the
// resulting InvalidProtocolBufferException crashed the app at every launch.
// House-battery vehicles lose power without warning: every DataStore must
// recover from a torn file, not brick the launcher.
private val Context.dataStore by preferencesDataStore(
    "helm_settings",
    corruptionHandler = androidx.datastore.core.handlers.ReplaceFileCorruptionHandler {
        android.util.Log.w("Helm", "helm_settings corrupted — resetting to defaults")
        androidx.datastore.preferences.core.emptyPreferences()
    })

/**
 * Single source of truth for user settings. Backed by DataStore so edits
 * survive reboots. Exposes [state] as a hot StateFlow the UI binds to;
 * writes go through [update]. First home for config that used to be inline
 * constants — more fields (hotspot SSID, Renogy MAC, GPIO pin…) migrate here
 * over time.
 */
class SettingsRepository(context: Context) {
    private val ds = context.dataStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val appContext = context.applicationContext

    init {
        // Refresh the torn-file shadow copy (PrefsGuard) after the first
        // successful read and every settings change, debounced to coalesce
        // bursts. ds.data only emits after the file is safely on disk, so
        // the snapshot is always of a complete file.
        scope.launch {
            ds.data.debounce(3_000).collect {
                PrefsGuard.backup(appContext, "helm_settings")
            }
        }
    }

    private val mapped = ds.data.map { p ->
        HelmSettings(
            scpHost = p[HOST] ?: HelmSettings().scpHost,
            scpPort = p[PORT] ?: HelmSettings().scpPort,
            scpUser = p[USER] ?: "",
            scpPass = p[PASS] ?: "",
            scpPath = p[PATH] ?: HelmSettings().scpPath,
            navZooms = ZOOMS.mapIndexed { i, k ->
                p[k] ?: HelmSettings().navZooms[i]
            },
            paneLeft = p[PANE_L] ?: HelmSettings().paneLeft,
            paneRight = p[PANE_R] ?: HelmSettings().paneRight,
            paneSplit = p[PANE_SPLIT] ?: HelmSettings().paneSplit,
            revMirror = p[REV_MIRROR] ?: HelmSettings().revMirror,
            revGuide = p[RG_ON] ?: HelmSettings().revGuide,
            revGuideBottomPct = p[RG_BOTTOM] ?: HelmSettings().revGuideBottomPct,
            revGuideTopPct = p[RG_TOP] ?: HelmSettings().revGuideTopPct,
            revGuideHeightPct = p[RG_HEIGHT] ?: HelmSettings().revGuideHeightPct,
            revGuideOffsetPct = p[RG_OFFSET] ?: HelmSettings().revGuideOffsetPct,
            revGuideCurvePct = p[RG_CURVE] ?: HelmSettings().revGuideCurvePct,
            startupRearCam = p[STARTUP_REAR_CAM] ?: HelmSettings().startupRearCam,
            hotspotSsid = p[HS_SSID] ?: HelmSettings().hotspotSsid,
            hotspotPass = p[HS_PASS] ?: HelmSettings().hotspotPass,
            staBssid = p[STA_BSSID] ?: HelmSettings().staBssid,
            renogyMac = p[REN_MAC] ?: HelmSettings().renogyMac,
            tiltCal = p[TILT_CAL] ?: "",
            tiltInvertRoll = p[TILT_INV_ROLL] ?: HelmSettings().tiltInvertRoll,
            tiltInvertPitch = p[TILT_INV_PITCH] ?: HelmSettings().tiltInvertPitch,
            starlinkCapGb = p[SL_CAP_GB] ?: HelmSettings().starlinkCapGb,
            starlinkAnchorDay = p[SL_ANCHOR] ?: HelmSettings().starlinkAnchorDay,
            vncGuard = p[VNC_GUARD] ?: HelmSettings().vncGuard,
            vncTimeoutMin = p[VNC_TIMEOUT] ?: HelmSettings().vncTimeoutMin,
            sdrPpm = p[SDR_PPM] ?: HelmSettings().sdrPpm,
            rpmVolEnabled = p[RV_ENABLED] ?: HelmSettings().rpmVolEnabled,
            rpmVolLowRpm = p[RV_LOW_RPM] ?: HelmSettings().rpmVolLowRpm,
            rpmVolHighRpm = p[RV_HIGH_RPM] ?: HelmSettings().rpmVolHighRpm,
            rpmVolBoostPct = p[RV_BOOST] ?: HelmSettings().rpmVolBoostPct,
            placesRegion = p[PLACES_REGION] ?: HelmSettings().placesRegion,
            castOn = p[CAST_ON] ?: HelmSettings().castOn,
            castUrl = p[CAST_URL] ?: "",
            castMain = p[CAST_MAIN] ?: HelmSettings().castMain,
            castPip = p[CAST_PIP] ?: HelmSettings().castPip,
            castPipOn = p[CAST_PIP_ON] ?: HelmSettings().castPipOn,
            castRes = p[CAST_RES] ?: HelmSettings().castRes,
            lastFix = p[LAST_FIX] ?: "",
        )
    }

    val state: StateFlow<HelmSettings> =
        mapped.stateIn(scope, SharingStarted.Eagerly, HelmSettings())

    /**
     * First value actually read from disk. [state] starts as the defaults
     * before DataStore loads — restore-on-boot paths must await this instead
     * of racing state.value.
     */
    suspend fun awaitLoaded(): HelmSettings = mapped.first()

    fun setScp(host: String, port: Int, user: String, pass: String, path: String) {
        scope.launch {
            ds.edit {
                it[HOST] = host; it[PORT] = port
                it[USER] = user; it[PASS] = pass; it[PATH] = path
            }
        }
    }

    fun setRevMirror(on: Boolean) {
        scope.launch { ds.edit { it[REV_MIRROR] = on } }
    }

    fun setRevGuide(
        enabled: Boolean, bottomPct: Int, topPct: Int,
        heightPct: Int, offsetPct: Int, curvePct: Int,
    ) {
        scope.launch {
            ds.edit {
                it[RG_ON] = enabled
                it[RG_BOTTOM] = bottomPct.coerceIn(10, 100)
                it[RG_TOP] = topPct.coerceIn(5, 100)
                it[RG_HEIGHT] = heightPct.coerceIn(10, 90)
                it[RG_OFFSET] = offsetPct.coerceIn(-30, 30)
                it[RG_CURVE] = curvePct.coerceIn(-50, 50)
            }
        }
    }

    fun setStartupRearCam(on: Boolean) {
        scope.launch { ds.edit { it[STARTUP_REAR_CAM] = on } }
    }

    fun setNet(ssid: String, pass: String, bssid: String) {
        scope.launch {
            ds.edit { it[HS_SSID] = ssid; it[HS_PASS] = pass; it[STA_BSSID] = bssid }
        }
    }

    fun setRenogyMac(mac: String) {
        scope.launch { ds.edit { it[REN_MAC] = mac } }
    }

    fun setTiltCal(cal: String) {
        scope.launch { ds.edit { it[TILT_CAL] = cal } }
    }

    fun setTiltInvert(roll: Boolean, pitch: Boolean) {
        scope.launch { ds.edit { it[TILT_INV_ROLL] = roll; it[TILT_INV_PITCH] = pitch } }
    }

    fun setStarlinkPlan(anchorDay: Int, capGb: Float) {
        scope.launch {
            ds.edit {
                it[SL_ANCHOR] = anchorDay.coerceIn(1, 28)
                it[SL_CAP_GB] = capGb.coerceAtLeast(0f)
            }
        }
    }

    fun setVncGuard(enabled: Boolean, timeoutMin: Int) {
        scope.launch {
            ds.edit {
                it[VNC_GUARD] = enabled
                it[VNC_TIMEOUT] = timeoutMin.coerceIn(1, 120)
            }
        }
    }

    fun setSdrPpm(ppm: Int) {
        scope.launch { ds.edit { it[SDR_PPM] = ppm.coerceIn(-300, 300) } }
    }

    fun setRpmVolume(enabled: Boolean, lowRpm: Int, highRpm: Int, boostPct: Int) {
        scope.launch {
            // Upper point must sit meaningfully above the lower one or the
            // interpolation slope goes vertical/negative.
            val lo = lowRpm.coerceIn(400, 3000)
            ds.edit {
                it[RV_ENABLED] = enabled
                it[RV_LOW_RPM] = lo
                it[RV_HIGH_RPM] = highRpm.coerceIn(lo + 200, 6000)
                it[RV_BOOST] = boostPct.coerceIn(0, 50)
            }
        }
    }

    fun setCastConfig(url: String, main: String, pip: String, pipOn: Boolean, res: Int) {
        scope.launch {
            ds.edit {
                it[CAST_URL] = url.trim()
                it[CAST_MAIN] = main; it[CAST_PIP] = pip
                it[CAST_PIP_ON] = pipOn
                it[CAST_RES] = res.coerceIn(0, 1080)
            }
        }
    }

    fun setCastOn(on: Boolean) {
        scope.launch { ds.edit { it[CAST_ON] = on } }
    }

    fun setPlacesRegion(region: String) {
        scope.launch { ds.edit { it[PLACES_REGION] = region } }
    }

    fun setLastFix(lat: Double, lon: Double) {
        // Locale.US: a comma decimal separator would corrupt the "lat,lon" split.
        scope.launch {
            ds.edit { it[LAST_FIX] = "%.5f,%.5f".format(java.util.Locale.US, lat, lon) }
        }
    }

    fun setPaneLayout(left: String, right: String, split: Float) {
        scope.launch {
            ds.edit { it[PANE_L] = left; it[PANE_R] = right; it[PANE_SPLIT] = split }
        }
    }

    fun setNavZoom(index: Int, zoom: Double) {
        val key = ZOOMS.getOrNull(index) ?: return
        scope.launch { ds.edit { it[key] = zoom } }
    }

    companion object {
        private val HOST = stringPreferencesKey("scp_host")
        private val PORT = intPreferencesKey("scp_port")
        private val USER = stringPreferencesKey("scp_user")
        private val PASS = stringPreferencesKey("scp_pass")
        private val PATH = stringPreferencesKey("scp_path")
        private val PANE_L = stringPreferencesKey("pane_left")
        private val PANE_R = stringPreferencesKey("pane_right")
        private val PANE_SPLIT = floatPreferencesKey("pane_split")
        private val REV_MIRROR = booleanPreferencesKey("rev_mirror")
        private val RG_ON = booleanPreferencesKey("rev_guide")
        private val RG_BOTTOM = intPreferencesKey("rev_guide_bottom")
        private val RG_TOP = intPreferencesKey("rev_guide_top")
        private val RG_HEIGHT = intPreferencesKey("rev_guide_height")
        private val RG_OFFSET = intPreferencesKey("rev_guide_offset")
        private val RG_CURVE = intPreferencesKey("rev_guide_curve")
        private val STARTUP_REAR_CAM = booleanPreferencesKey("startup_rear_cam")
        private val HS_SSID = stringPreferencesKey("hotspot_ssid")
        private val HS_PASS = stringPreferencesKey("hotspot_pass")
        private val STA_BSSID = stringPreferencesKey("sta_bssid")
        private val REN_MAC = stringPreferencesKey("renogy_mac")
        private val TILT_CAL = stringPreferencesKey("tilt_cal")
        private val TILT_INV_ROLL = booleanPreferencesKey("tilt_inv_roll")
        private val TILT_INV_PITCH = booleanPreferencesKey("tilt_inv_pitch")
        private val SL_CAP_GB = floatPreferencesKey("starlink_cap_gb")
        private val SL_ANCHOR = intPreferencesKey("starlink_anchor_day")
        private val VNC_GUARD = booleanPreferencesKey("vnc_guard")
        private val VNC_TIMEOUT = intPreferencesKey("vnc_timeout_min")
        private val SDR_PPM = intPreferencesKey("sdr_ppm")
        private val RV_ENABLED = booleanPreferencesKey("rpm_vol_enabled")
        private val RV_LOW_RPM = intPreferencesKey("rpm_vol_low_rpm")
        private val RV_HIGH_RPM = intPreferencesKey("rpm_vol_high_rpm")
        private val RV_BOOST = intPreferencesKey("rpm_vol_boost_pct")
        private val PLACES_REGION = stringPreferencesKey("places_region")
        private val CAST_ON = booleanPreferencesKey("cast_on")
        private val CAST_URL = stringPreferencesKey("cast_url")
        private val CAST_MAIN = stringPreferencesKey("cast_main")
        private val CAST_PIP = stringPreferencesKey("cast_pip")
        private val CAST_PIP_ON = booleanPreferencesKey("cast_pip_on")
        private val CAST_RES = intPreferencesKey("cast_res")
        private val LAST_FIX = stringPreferencesKey("last_fix")
        private val ZOOMS = listOf(
            doublePreferencesKey("nav_zoom_1"),
            doublePreferencesKey("nav_zoom_2"),
            doublePreferencesKey("nav_zoom_3"),
        )
    }
}
