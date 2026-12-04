# FEATURES.md — specification & status

Format per feature: **Goal → Behavior → Implementation → Status → Acceptance
→ Open work.** "Verified" means tested on the truck; nothing is verified yet
(codebase not compiled — see CLAUDE.md).

---

## 1. Pane / dock UI

**Goal.** Two informational or control surfaces visible at once (Maps +
Spotify, Maps + gauges, drone + thermal), rearrangeable in two taps while
driving.

**Behavior.** Status strip (clock, link dots, house SOC, ECT, speed,
REVERSE flag) → two panes with a draggable divider (28–72% clamp) → dock
bar with widget chips, swap (⇄), and SPLIT/SINGLE toggle. Pane header tap
opens a widget picker grid. Any widget in any slot.

**Implementation.** `ui/PaneManager.kt` (state), `ui/DashboardShell.kt`
(layout), `widgets/WidgetContent.kt` (router).

**Startup layout (2026-12-04).** Every launch comes up VEHICLE | MEDIA —
fixed by owner spec, the last-used panes are deliberately not restored
(only the split fraction persists). On top of that, the **key-on backup
cam** (toggle in Settings → REVERSE CAMERA, default on): this truck has no
reverse-lamp wire into the hat yet, and a start's first move is almost
always backing out, so the left pane shows the rear camera until speed
first passes 10 mph (OBD or GPS, whichever reports first), then
auto-switches to VEHICLE. The trigger is each **ELM327 `connected` rising
edge** — the head unit is house-battery powered, so the app outlives
ignition by days and "app launch" fires essentially never (v1 keyed on
launch and was dead on arrival); the ELM poll loop exits on a dead bus and
reconnects ~5 s after key-on, making link-up the ignition signal
(CanRepository already resets the trip on it). Re-arms every cycle;
skipped if already moving >10 mph (mid-drive ELM/USB flap must not cover
the gauges); a manual pane change while the cam is up cancels that cycle's
auto-switch.

**Status.** Complete, uncompiled.

**Acceptance.** Divider drag is smooth at 60 fps with a live RTSP pane on
one side; widget switch < 300 ms; no state loss in the surviving pane when
toggling SPLIT/SINGLE.

**Open.** Optional third mini-pane row for 1200 px-wide screens;
long-press dock chip = send to left pane explicitly; wire the reverse lamp
into the hat so the overlay replaces the 10 mph heuristic.

---

## 2. CAN / OBD-II integration

**Goal.** Live powertrain truth: RPM, speed, coolant/intake temp, throttle,
MAF, fuel level, module voltage, instant + average MPG derived from MAF.

**Behavior.** Auto-connects to any USB ELM327 (CH340/FTDI/CP2102/PL2303
handled by usb-serial-for-android); polls fast PIDs at ~8 Hz, slow PIDs
every 10th cycle; reconnects forever on failure. Data feeds the VEHICLE
widget and the status strip.

**Implementation.** `can/Elm327Manager.kt` (protocol), `can/CanRepository.kt`
(state + `MpgIntegrator`). 2008 Xterra = ISO 15765-4 CAN 11-bit/500k; ATSP0
auto-detect is used anyway.

**Status.** Complete, uncompiled.

**Acceptance.** RPM pane latency subjectively < 250 ms vs tach; MPG within
~10% of hand-calculated tank average; unplugging/replugging the dongle
recovers within 5 s without app restart.

**Compact layout (2026-12-04).** The VEHICLE widget adapts to its pane:
below 700 dp wide (the right dock slot is ~560 dp) it drops the 60 s trend
graph, gives the RPM dial the left half with speed + DTC + level bubble
stacked on the right, and wraps the readout strips into weighted grids
(2 × 3 stats, 2 × 2 range/fuel). The wide layout's single-row strips
overflowed the narrow pane and Compose wrapped the squeezed text one
character per line. Stat readouts are non-selectable in compact mode —
there is no trend graph for the selection to drive.

**DTCs (2026-12-04).** Stored codes (mode 03) show under the MPH numeral
with offline descriptions from `can/DtcCatalog.kt` (specific map →
per-cylinder patterns → SAE subsystem band, so every code gets a line).
CLEAR CODES chip = mode 04 via the ELM inject channel, two-tap confirm
with a 5 s arm window; the next slow-cycle 0101 poll (~1.25 s) confirms
the clear on screen. Mode 04 also wipes freeze frames and readiness
monitors — that's the OBD spec.

**Open.** PID support probing (0100 bitmask) instead of blind polling;
genuine OBDLink handles higher poll rates — make cycle delay adaptive;
freeze-frame (mode 02) auto-capture into the planned telemetry journal.

---

## 3. Raw CAN (SocketCAN, IO hat)

**Goal.** Broadcast-frame access (gear, wheel speeds, steering angle) at
full bus rate for reverse-engineering the D40 body/powertrain bus.

**Implementation plan.** MCP2515 or RK3588 CAN pins + transceiver → kernel
DT overlay → `can0` at 500k → 30-line JNI (`docs/SOCKETCAN.md` has the
complete C source) → `SnifferWidget` shows frames grouped by arbitration ID
with per-byte change highlighting.

**Status.** Stub + full guide. JNI not built; kernel config on the Khadas
image unverified.

**Acceptance.** `candump can0` shows traffic; SnifferWidget streams ≥ 500
frames/s without jank; a gear-position ID is identified and wired into
`VehicleState.reverse` as the fast source.

---

## 4. Reverse detection + auto backup camera

**Goal.** Rear camera fills the screen the moment R engages, over anything,
even if Helm's UI isn't foreground; disappears when out of gear.

**Behavior.** `GpioReverseSensor` polls a sysfs GPIO at 150 ms (reverse-lamp
12 V → PC817 opto → hat GPIO; wiring in README). `ReverseOverlayService`
(foreground, SYSTEM_ALERT_WINDOW) collects `VehicleState.reverse` and
adds/removes a full-screen surface on the rear RTSP stream — since
2026-12-04 via the low-latency RTSP→MediaCodec path (see §5), with LibVLC
as automatic fallback.

**Status.** Complete, uncompiled. GPIO pin number is a placeholder
(`gpio113`) — set per actual hat pinout.

**Acceptance.** R-engage → image on glass < 1.0 s (stream startup
dominates); overlay never wedges (leaving R always removes it, including
if the stream died); survives Helm UI being killed.

**Open.** Keep the rear stream warm (paused pipeline) to cut startup to
~300 ms; optional guide-line overlay (static SVG over the video); CVBS/USB
capture fallback source for sub-100 ms latency (registry already
source-agnostic).

---

## 5. Camera panes (Viofo A329 ×3, drone, thermal)

**Goal.** On-demand forward / cabin / rear / drone / thermal views as
dockable panes.

**Behavior/impl.** `CameraRegistry` holds RTSP URLs (static leases assumed;
paths `/live`, `/live2`, `/live3` must be verified with ffprobe against
A329 firmware). `RtspView` = LibVLC, TCP, hw decode, 600 ms caching for
non-critical panes, 150 ms for rear/drone.

**Low-latency path (2026-12-04).** `lowLatency` cams no longer go through
LibVLC: `CamView` routes them to a purpose-built RTSP→MediaCodec pipeline
(`RtspSession` TCP-interleaved client → `RtpDepacketizer` → MediaCodec with
`KEY_LOW_LATENCY`, every output frame released to the surface the instant
it decodes — no clock, no jitter buffer, no A/V sync). This is what the
Viofo's own app does and why it beat LibVLC by ~200+ ms; measured against
the truck's A329S (H.264, packetization-mode=1, SPS/PPS in SDP, no audio
track). LIVE555 gotcha, learned live: PLAY must target the DESCRIBE's
`Content-Base` (`/000002D5/`), not the request URL (`/live`) — 404
otherwise. H.265 depacketization included for FPV relays. If the pipeline
can't handle a stream (no decoder, SDP surprise, 8 failed connects with
zero frames) the pane falls back to LibVLC for its lifetime — a merely
asleep camera just shows the reconnect banner. Pure parse layer
(`Sdp`, `RtpDepacketizer`) is JVM-unit-tested against the camera's real
SDP (`RtpPipelineTest`). Thermal = UVC via libausbc;
`ThermalView` is a documented placeholder (`docs/THERMAL.md` has the
fragment). Thermal is **nested inside the CAM pane** as a THERMAL chip
alongside REAR/FRONT/CABIN (it's a separate UVC source, so a mode toggle,
not a Viofo channel switch) — there is no standalone thermal dock button.

**Status.** RTSP complete/uncompiled; thermal needs the ~20-line fragment
and VID/PID filter.

**Acceptance.** Two simultaneous RTSP panes decode at full rate on RK3588;
stream loss shows a reconnect state rather than a frozen frame (currently
freezes — Open); thermal renders and survives USB re-enumeration.

**Clip browser / downloads** (`ViofoClips` + CAM pane RECORDINGS). The
camera's clip index and the downloads themselves run through the root shell
(app sockets bind into the VPN tunnel and receive nothing — verified; root
is exempt). Downloads land in **`/storage/emulated/0/Movies/Helm/`** — a
public collection any file manager, gallery, or MTP session reads with no
root (the old app-private `Android/data` location is invisible on
Android 13+); files are media-scanned on save and survive an uninstall. The
browser shows a live progress bar (name · bar · %) driven by 1 s size polls
of the `.part` file, with a stall detector (~45 s no growth → error).

**Open.** Snapshot button (frame grab to /sdcard/Helm/); 2×2 quad view
widget; InfiRay raw-frame spot-temp readout; glass-to-glass latency
measurement (two-screen clock test) to put a number on the new path.

---

## 6. Audio (universal transport + Spotify rich control)

**Goal.** Control whatever is playing — Spotify, YT Music, Audible,
podcasts — from one pane with album art, without reimplementing players.

**Behavior/impl.** `MediaRepository` enumerates every active MediaSession
(requires one-time Notification Access grant); pane shows source chips,
art-backed now-playing, prev/play-pause/next. `SpotifyRemote` layers the
App Remote SDK for playlist/URI playback (needs CLIENT_ID + AAR).
Tapping a source with no session launches the app.

**Status.** Universal transport complete/uncompiled. Spotify needs
developer registration.

**Acceptance.** Chips appear within 2 s of a player starting; transport
controls affect the right app when several are active; art updates on
track change without polling jank.

**RPM volume (2026-12-04, relative model).** `media/RpmVolume.kt`: the
operator's manual volume is always the anchor; the system only ADDS a
boost scaling 0 → max-boost% (default +20%) between the idle and upper
RPM set-points (defaults 700 → 2000 RPM). `applied = base + boost(rpm)`,
where base is derived, never configured: any manual volume change
re-anchors base = set-level − boost(current RPM), so what the operator
chose holds at the RPM where they chose it and scales from there. (v1
used absolute set-points and kept overriding the operator's level —
replaced same day.) Config in Settings → RPM VOLUME; AUTO quick-toggle
chip on the dock's volume pill. RPM is EMA-smoothed (~3 s), volume moves
at most one index per second with a ¾-step deadband so shifts can't pump
it; hands-off entirely when disabled, ECU-offline, or the engine isn't
running, and base re-derives from the live volume whenever steering
resumes.

**Stop → picker → Plex (2026-12-04).** The transport view gained a ■ STOP
chip: hard-stops the session (transportControls.stop(), not pause) and
flips to the MEDIA APPS picker grid regardless of whether the session
lingers (apps vary on stop(), so the flip is explicit UI state, auto-
dismissed the moment something new actually plays; a "← NOW PLAYING"
chip goes back without starting anything). Plex is pinned onto the
picker — it ships no MediaBrowserService (verified on-device), so the
discovery query can't find it. The picker is Plex's only entry point by
owner spec: a PLEX dock chip shipped briefly on 2026-12-04 and was
removed the same day (dock stays widgets-only); HOME returns to the
dash from inside Plex either way.

**Open.** Volume routing panel (per-stream AudioManager); Spotify
playlist browser grid; steering-wheel-button → transport mapping once raw
CAN exposes SWC frames.

---

## 7. SDR (RTL-SDR: broadcast + voice-comms bands)

**Goal.** Tune broadcast FM/AM and the common US voice-comms services with a
live spectrum + waterfall; keep the pipeline generic enough to add decoders
(ADS-B, pagers) later.

**Behavior/impl.** `RtlUsbSource` (in-app librtlsdr over the head unit's own
USB) or `RtlTcpClient` (any LAN dongle) → 16 k IQ chunks → per-band
demodulator + `Fft.powerDb` (1024-pt Hann) → trace + 90-row ember waterfall.
Bands (`SdrBands`): **FM** (WBFM, scan + AUTO ppm), **AM** broadcast (MW via
RTL2832 direct sampling — below the R820T's 24 MHz floor), **AIR** (118–137
AM), **WX** (NOAA NBFM + SAME/WAT decode), **FRS/GMRS/MURS/MARINE** (NBFM
channel plans), **CB** (27 MHz AM, ch1–40 with 9·EMG/19·HWY tagged), **2M/70CM**
ham (NBFM). Three demods: `WbfmDemodulator`, `NbfmDemodulator`,
`AmDemodulator` (envelope). Fixed-plan bands show a scrollable channel list;
broadcast/aviation/ham tune continuously (band-scaled steps). Direct sampling
is set automatically from the tuned frequency (`IqSource.setDirectSampling`,
wired through the JNI to `rtlsdr_set_direct_sampling`).

**Status.** Verified on the Edge2 with a live dongle: FRS ch1 (462.56), CB
ch19 (27.185), band switching, channel lists, and the AM/direct-sampling path
all receive without crashing.

**Measurement model** (`Channel` in `Dsp.kt`, pure + unit-tested). The
published spectrum row is the linear average of 16 Hann FFTs (~64 ms) in
**dBFS** (full-scale tone = 0 dB; the unnormalised rows used to sit ~+17 dB
and saturated the display), with the RTL2832 DC spike notched (±2 kHz). From
that row: `noiseDb` = median bin (the floor); `rssiDb` = mean power over the
band's occupied bandwidth at centre (`SdrBand.bwHz`: FM ±100 kHz, NBFM 12.5,
AM 8); `offsetHz` = position of the signal found by sliding a window of 80 %
of the channel bandwidth across the search range and scoring each position by
its *trimmed* mean (top 10 % of bins dropped on wide windows, so the RTL's
single-bin birdies never score), taking the midpoint of the near-tie plateau,
then mean-shifting to the spur-clipped power centroid (3 passes); null unless
the best window is ≥5 dB over the floor. A matched detector like this is what
finds a weak FM station whose energy is spread over 200 bins with no single
bin standing out. Squelch and scan act on **SNR = rssi − noise**, so they are
independent of tuner gain/AGC and blind to anything outside the channel. The
RTL2832 digital AGC is off (it only rescales noise). Header shows
`dBFS · SNR`, live `Δ` offset, and the ppm in effect; the trace shades the
measured channel window and its vertical scale rides the floor (−6…+54 dB).

**Demod chain / bandwidth.** WBFM: 31-tap FIR channel filter at the IF
width + decimate ×4 → 256 kHz → discriminator → composite → 63-tap 15 kHz
audio FIR + decimate ×8 → 32 kHz mono → 75 µs de-emphasis. The audio FIR
was the fix for "garbled on a strong station": the previous boxcar-8 left
the 19 kHz pilot at −6 dB (aliasing to a 13 kHz whistle) and the 23–53 kHz
stereo subcarrier at −16 dB (aliasing onto the music), worse the cleaner the
signal. NBFM gets a 47-tap channel FIR at 32 kHz. **BW chip:** `BW·AUTO`
tracks the measured occupied bandwidth (`Channel.occupiedBandwidthHz`: walk
out from centre until 5 bins fall below floor+6 dB; EMA; clamped 40–100 % of
the band's nominal) so a weak/narrow signal gets a narrower filter and more
SNR; tapping cycles AUTO → nominal → 75 % → 50 %. The shaded window on the
trace is the filter in effect.

**RDS / RBDS** (`RdsDecoder`, pure, unit-tested end-to-end on a synthetic
composite). A PLL locks to the 19 kHz pilot; the 57 kHz subcarrier is its 3rd
harmonic, demodulated coherently on both I and Q (the spec allows either).
The RDS bit clock is exactly pilot/16, so sampling once per pilot cycle gives
16 samples/bit with no clock recovery — only the bit phase (max biphase
energy). Differential decode → 26-bit blocks by syndrome (`r(x) mod g(x)` ==
offset word A/B/C/C′/D) → 4-block groups → 0A/0B PS name, 2A/2B RadioText,
PTY (RBDS table), TP/TA, and PI → US callsign (K/W assignment range). Shown
under the dial: `KXXX · PS · PTY · ST · RDS n`, RadioText below. Resets on
retune. Validated three ways: syndrome/offset round-trip, a synthetic
composite, and the **full FM chain** (FM-modulated composite →
WbfmDemodulator → RdsDecoder decodes PS + RadioText), so the analog recovery
— pilot PLL, coherent 57 kHz demod, biphase timing — is proven end-to-end
offline. A field IQ capture at 98.7 MHz (Newport, strong stereo pilot) showed
a clean stereo DSB but no 57 kHz subcarrier — that station carries no RDS,
which the decoder correctly reports as no groups.

**Diagnostics** (field work over a link too thin for screenshots): librtlsdr
stderr is forwarded to logcat (`lib:` — PLL lock, rate, tuner detect); the
status line adds device-reported freq/rate/gain; a tuner sweep
(`touch <extfiles>/helm-sdr-sweep` before START) logs the strongest bin per
800 kHz step across 50–170 MHz to prove the dial maps to real RF; an inline
raw-IQ capture (`touch <extfiles>/helm-iq` while running) dumps 4 s of 8-bit
IQ at the current frequency to `helm-iq.bin` for offline DSP work. `SRC`
toggles the in-app USB driver vs an rtl_tcp server on localhost; `IF` cycles
the R820T IF filter; `GAIN` fixes tuner gain.

**Software AGC** (default). librtlsdr's R820T "auto gain" regulates to the
tuner's DVB-T detectors with a fixed 26.5 dB VGA and slams the SDR's 8-bit
ADC into the rails — field captures showed **33–54 % of IQ samples pinned at
0/255**, which garbles FM audio at healthy-looking SNR, kills RDS, and fakes
the noise floor. The repository now runs its own AGC: every chunk counts
clipped samples and tracks the peak; on >0.5 % clipping it steps the tuner
gain down the R820T table immediately, and after ~0.8 s of ≤−10 dBFS peaks it
steps up. The status line logs `sw<gain>/clip<pct>` and every `agc:` step.
The GAIN chip shows `GAIN·AUTO <dB>` and still cycles to fixed 20/30/40/49.6.

**GAIN chip.** Tuner gain: `GAIN·AGC` (R820T auto) → 20 → 30 → 40 → 49.6 dB
→ AGC (`IqSource.setTunerGain`; JNI `rtlsdr_set_tuner_gain`, rtl_tcp `0x04`).
Primarily a front-end diagnostic: read the SNR of a known station at each
step — a weak local station that gains 10–20 dB at a fixed 40 dB means the
AGC was starving the tuner; one that doesn't move at any gain means the
antenna/feed/dongle front end is the problem, not the software.

**PPM ±10.** Manual crystal correction (persisted, dial stays nominal) for
when AUTO has nothing strong enough to measure against, and to sanity-check
the sign: +100 ppm at 100.7 MHz must move a station by exactly +10.07 kHz on
the trace.

**AUTO (crystal correction).** Measures `Δ` over 6 averaged rows, converts it
to ppm (`−Δ/f`), applies `rtlsdr_set_freq_correction` (USB) / rtl_tcp `0x05`,
persists it (`HelmSettings.sdrPpm`), re-measures, and reports the residual in
the pane. The dial stays on the nominal frequency — broadcast/channel carriers
are exact, the dongle is what's off — and every band inherits the fix (a 40 ppm
error is a whole NBFM channel at 462 MHz). The carrier search is bounded by
what a crystal can physically be off (±150 ppm → ±14 kHz at 96 MHz), never the
channel spacing: on a weak station a narrow RTL spur 80 kHz out otherwise
out-scores the real carrier. AUTO never moves the dial; an implied |ppm| > 150
is reported as "not a crystal error; use FINE", and a correction that diverges
on re-measure is reverted with a message. Calibrate on a strong FM broadcast;
UHF inherits the result. Manual **FINE** row (±1/±10 kHz) for landing off-grid
carriers by hand — the `Δ` readout shows the residual live.

**Squelch.** SNR gate (`SdrRepository`): in-channel SNR evaluated every chunk
from the running average, audio muted below an adjustable threshold (default
+8 dB over the floor, 0…40) with 4 dB hysteresis so marginal signals don't
chatter; SAME still decodes pre-gate. UI shows the threshold (±2 dB) and a live
SIGNAL/muted dot.

**Tone decode.** `CtcssDetector` — Goertzel bank at the 50 EIA CTCSS tones over
~0.2 s windows, dominant-bin detection; the decoded PL tone (e.g. "PL 118.8")
shows in the squelch row. DCS (134.4-baud digital) is not decoded. Verified
live on FRS.

**Scan.** `SdrRepository.scan()` — FM parks the tuner every 800 kHz and judges
four 200 kHz channels per capture (offsets ±100/±300 kHz, inside the flat
passband) from a 2-row average: station = in-channel power (±80 kHz, keeps
HD-Radio sidebands out) ≥10 dB over that capture's floor; adjacent-channel
pairs keep the stronger when the weaker is >12 dB down. 25 retunes, ~4 s.
Channel bands hunt their plan and linger on any channel whose SNR is above
squelch. Every step waits for fresh post-retune spectrum rows (`awaitFrames`)
instead of a fixed sleep, so no verdict is made on IQ captured before the PLL
moved. SCAN toggle.

**Companion PTT downlink** (`POST /api/ptt`, token-gated). The phone holds a
socket open and streams raw 16 kHz mono 16-bit PCM after the headers; the
head unit plays it on the speakers (transient audio focus — music ducks and
returns) until the socket closes on button release. One talker at a time
(409 when busy). Verified end-to-end: a streamed 2 s tone played on the
truck and logged `ptt: live` / `ptt: done (2000 ms)`.

**Wi-Fi HAL watchdog** (`WifiHalWatchdog`, always-on from `VehicleService`).
Field event 2026-09-06: the Broadcom vendor HAL hung inside a SoftAp
`setCountryCode` binder call; the framework's Wi-Fi lock stayed held,
system_server's binder pool starved, apps mass-ANR'd and Wi-Fi + the VPN
died — and a warm reboot doesn't clear it (the radio keeps power). The
watchdog probes `timeout 10 cmd wifi status` through the root shell every
30 s (out-of-process, so a wedge can't eat app threads); three consecutive
hangs kill `android.hardware.wifi-service`, which init restarts and whose
binder-death aborts the stuck calls. 10-min cooldown, 3 recoveries per boot
then loud logging only. Field rule when the cap is hit: cut power, don't
warm-reboot.

**Antenna/TX info.** ⓘ button at the waterfall's bottom-right pops a per-band
panel: ideal antenna type + length (from `SdrBand.antenna`), a live λ/4·λ/2 for
the tuned frequency, the tone-decode note, and TX status. Each band carries TX
legality/licensing (`SdrBand.tx`) and there's a disabled 🎙 PTT scaffold in the
header — **RX-only today**; flip `TX_RADIO` and wire PTT + a mic path when a
transmit-capable SDR replaces the RTL dongle.

**Open.** Stereo pilot + RDS; presets in DataStore; DCS decode; frequency
drag-to-tune; TX chain (PTT keying, CTCSS encode, repeater offset/tone) once TX
hardware lands.

---

## 8. House battery (Renogy BLE) + system battery mirroring

**Goal.** Pack SOC/V/A/temps/cells in a pane and in the status strip — and
Android's own battery indicator reports the house pack.

**Behavior/impl.** `RenogyBleClient`: Modbus-RTU over GATT (FFD1 write /
FFF1 notify, CRC16, fragment reassembly). `BatteryRepository`: 5 s poll,
two register maps (`SMART_BATTERY` 5000-range: SOC, signed A, remaining/
total Ah, cells, temp, runtime estimate; `BT2_CONTROLLER` 0x0100-range).
`SystemBatteryBridge`: root `dumpsys battery` overrides so BatteryService,
the status-bar icon, and all apps see the pack; re-pushed only on change;
`reset` restores stock. Since 2026-12-04 it mirrors the SOC **level only**
(status pinned to discharging): every solar/alternator charge start was
firing the OS charging animation on the dash. Charge state lives on the
power pane.

**Status.** Complete, uncompiled. MAC/kind/deviceId are placeholders.
Standalone 500 A shunt monitor registers are NOT documented — needs one
nRF Connect capture if that's the installed unit.

**Acceptance.** SOC in strip within 15 s of boot; survives BLE dropouts
(8 s reconnect); Android quick-settings % matches pane %; no OS charging
animation on charge start/stop; low-SOC Battery Saver behavior decided
(keep or `low_power_trigger_level 0`).

**Open.** Charge/discharge history sparkline (Room or ring buffer);
low-SOC alert banner + optional relay shed via IO hat; multi-battery hub
support (iterate deviceId 48..).

---

## 9. External apps side-by-side (freeform)

**Goal.** Real Google Maps / OsmAnd / ATAK running beside Helm panes.

**Impl.** `system/AppLauncher.launchInBounds` — freeform windowing via
ActivityOptions launch bounds + reflected `setLaunchWindowingMode(5)`.
Device needs `enable_freeform_support` + `force_resizable_activities`.

**Status.** Complete, uncompiled. Hidden-API reflection is
image-dependent; degrade path (bounds only) in place.

**Open.** "Pin external app as pane" — a pane type that reserves its rect
and re-launches the app into it on layout changes.

---

## 10. Always-on / boot behavior

**Goal.** All links live from power-on without touching the screen; UI is
HOME so any reboot lands in Helm.

**Impl.** `BootReceiver` → `VehicleService` (foreground, START_STICKY)
starts CAN, media, battery, and spawns `ReverseOverlayService`. Kiosk
window flags + KEEP_SCREEN_ON in MainActivity.

**Single instance (2026-12-04).** MainActivity is
`launchMode="singleInstance"` + `excludeFromRecents="true"`. With
singleTask, every launch path (HOME press, launcher icon, adb `am start`,
USB-attach) minted standard-type tasks, dead ones lingered as Recents
ghost cards, and tapping a ghost resurrected a second live dashboard —
two DashboardShells fighting over pane persistence and the key-on cam.
Found 3 Helm tasks in Recents on 2026-12-04. Also requires Helm to
actually hold the HOME role (`cmd role add-role-holder --user 0
android.app.role.HOME com.xterra.helm`) — the device still had
launcher3 as default home, so the HOME button was leaving the dash.

**Acceptance.** Cold boot → reverse detection armed before the launcher is
even visible; 72 h soak with zero service deaths (watch `dumpsys activity
services`).

---

## 11. Offline nav map + turn-by-turn

**Goal.** A self-contained nav surface for a mobile, often off-grid vehicle:
topo/imagery map, waypoints, and full turn-by-turn — all without internet.

**Impl.** MapLibre Native map (`nav/NavMap.kt`): USGS topo/imagery over 3D
terrain, GPS puck from the USB receiver, follow-behind chase cam, waypoints
(GeoJSON, backed up to the NAS). Routing is embedded GraphHopper 7.0
(`nav/route/`): a pre-built Pacific-NW graph (OR+WA+ID, ~453 MB) loaded
memory-mapped so heap stays flat; CH prepared at import. Pure guidance math
(`Navigator.kt`, unit-tested) snaps the fix to the route each GPS update for
distance-to-turn, ETA, off-route and auto-reroute. UI (`NavGuidanceUi.kt`):
cyan route line, top-center turn banner (glyph + distance + street + trip
strip), tap-a-waypoint-to-navigate. Offline voice via on-device TTS
(`NavVoice.kt`).

**Search** (`nav/route/Geocoder.kt`): address/business lookup via Photon
(OSM, keyless — the one online call in the nav path; routing stays offline).
Results are re-ranked client-side by true distance from the fix so the
nearest match leads, shown with distances; picking one routes to it offline.

**Cache management** lives in the Settings pane ("OFFLINE MAPS & NAV"):
map-tile regions (per-region delete, total), the auto "viewed-area" ambient
cache (clear), and the routing graph (size, loaded state, delete). The nav
pane keeps a single **CACHE THIS VIEW** capture button (it needs the framed
viewport). Full build/provision runbook and the two Android/ART gotchas
(mmap vs OOM, the `SourceVersion` shim) in [`NAV_OFFLINE.md`](NAV_OFFLINE.md).

**Night map (2026-12-04).** The map follows the day/night theme: in night
theme the raster base is dimmed in the style itself (`MapStyles.nightPaint`
— per-base `raster-brightness-max`: topo 0.30, IMG+TOPO 0.45, SAT 0.55, plus
a small contrast boost on topo so contours survive the compress, and −0.15
saturation). Restyles through the same `applyStyle` path as the base
toggle, so the AUTO solar flip at dusk re-skins the map live; tiles repaint
from cache, not re-fetch. Owner veto: full-bright USGS white at night.

**Cold-start camera (2026-12-04).** `GpsRepository` persists the fix to
DataStore (`last_fix`, first fix per boot then every ~500 m) and the map
opens its camera there instead of the old hardcoded Bend default, which
streamed a z12 tilted view over Starlink on every launch. No stored fix →
MapLibre's world-z0 default (~1 tile) until the first live fix locks on.

**Status.** Engine + guidance + search verified on the Edge2 (search
"Starbucks" → nearest at 0.1 mi → 0.4 mi offline route). UI wired to
`NavRepository` StateFlow.

**Open.** Traveled-vs-remaining route styling (split the line at the snap
point); lane/exit hints; settings-screen home/work destination presets.
