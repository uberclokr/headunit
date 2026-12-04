package com.xterra.helm.can

/**
 * Offline J2012 DTC descriptions. Specific codes first (the ones a VQ40/D40
 * platform plausibly throws, plus the universal classics), pattern families
 * next (per-cylinder misfire/injector), then the SAE subsystem band as a
 * catch-all — every code gets *some* human-readable line without shipping a
 * megabyte database.
 */
object DtcCatalog {

    fun describe(code: String): String {
        known[code]?.let { return it }
        // Per-cylinder families: last digit = cylinder (VQ40 has 6).
        if (code.length == 5 && code.startsWith("P030") && code[4] in '1'..'9')
            return "Cylinder ${code[4]} misfire"
        if (code.length == 5 && code.startsWith("P020") && code[4] in '1'..'9')
            return "Injector ${code[4]} circuit"
        return band(code)
    }

    private fun band(code: String): String {
        if (code.length < 5) return "Unknown code"
        val sys = when (code[0]) {
            'P' -> when (code.substring(1, 3)) {
                "00" -> "Fuel/air metering, aux emissions"
                "01" -> "Fuel/air metering (sensors)"
                "02" -> "Fuel/air metering (injectors)"
                "03" -> "Ignition / misfire"
                "04" -> "Auxiliary emission controls"
                "05" -> "Speed / idle control"
                "06" -> "ECM / output circuits"
                "07", "08", "09" -> "Transmission"
                else -> "Powertrain (manufacturer)"
            }
            'C' -> "Chassis (ABS/steering/suspension)"
            'B' -> "Body (airbag/locks/cluster)"
            'U' -> "Network / CAN communication"
            else -> "Unknown system"
        }
        return sys
    }

    private val known = mapOf(
        // Air metering — the ones adjacent to the live P0104 case included.
        "P0100" to "MAF circuit malfunction",
        "P0101" to "MAF range/performance",
        "P0102" to "MAF circuit low input",
        "P0103" to "MAF circuit high input",
        "P0104" to "MAF circuit intermittent",
        "P0105" to "MAP circuit malfunction",
        "P0106" to "MAP range/performance",
        "P0110" to "IAT sensor circuit",
        "P0111" to "IAT range/performance",
        "P0112" to "IAT circuit low",
        "P0113" to "IAT circuit high",
        "P0115" to "Coolant temp sensor circuit",
        "P0116" to "Coolant temp range/performance",
        "P0117" to "Coolant temp circuit low",
        "P0118" to "Coolant temp circuit high",
        "P0120" to "TPS circuit malfunction",
        "P0121" to "TPS range/performance",
        "P0122" to "TPS circuit low",
        "P0123" to "TPS circuit high",
        "P0125" to "Insufficient coolant temp for closed loop",
        "P0128" to "Thermostat below regulating temp",
        // O2 sensors (bank 1 = right/firewall side on VQ40, bank 2 = left).
        "P0130" to "O2 sensor circuit (B1S1)",
        "P0131" to "O2 low voltage (B1S1)",
        "P0132" to "O2 high voltage (B1S1)",
        "P0133" to "O2 slow response (B1S1)",
        "P0134" to "O2 no activity (B1S1)",
        "P0137" to "O2 low voltage (B1S2)",
        "P0138" to "O2 high voltage (B1S2)",
        "P0150" to "O2 sensor circuit (B2S1)",
        "P0151" to "O2 low voltage (B2S1)",
        "P0152" to "O2 high voltage (B2S1)",
        "P0153" to "O2 slow response (B2S1)",
        "P0157" to "O2 low voltage (B2S2)",
        "P0158" to "O2 high voltage (B2S2)",
        "P0171" to "System too lean (bank 1)",
        "P0172" to "System too rich (bank 1)",
        "P0174" to "System too lean (bank 2)",
        "P0175" to "System too rich (bank 2)",
        "P0181" to "Fuel temp sensor range",
        // Ignition / misfire.
        "P0300" to "Random/multiple misfire",
        "P0325" to "Knock sensor circuit (bank 1)",
        "P0327" to "Knock sensor low (bank 1)",
        "P0335" to "Crankshaft position sensor",
        "P0340" to "Camshaft position sensor (bank 1)",
        "P0345" to "Camshaft position sensor (bank 2)",
        // Cam timing (VQ40 intake valve timing control).
        "P0011" to "Intake valve timing over-advanced (B1)",
        "P0014" to "Exhaust valve timing over-advanced (B1)",
        "P0021" to "Intake valve timing over-advanced (B2)",
        "P0075" to "Intake valve timing solenoid (B1)",
        "P0081" to "Intake valve timing solenoid (B2)",
        // Emissions / EVAP / cat.
        "P0420" to "Catalyst efficiency below threshold (B1)",
        "P0430" to "Catalyst efficiency below threshold (B2)",
        "P0440" to "EVAP system malfunction",
        "P0442" to "EVAP small leak",
        "P0446" to "EVAP vent control circuit",
        "P0447" to "EVAP vent valve open",
        "P0448" to "EVAP vent valve closed",
        "P0455" to "EVAP gross leak (check gas cap)",
        "P0456" to "EVAP very small leak",
        "P0462" to "Fuel level sensor low",
        "P0463" to "Fuel level sensor high",
        // Speed / idle / voltage.
        "P0500" to "Vehicle speed sensor",
        "P0505" to "Idle air control system",
        "P0506" to "Idle speed low",
        "P0507" to "Idle speed high",
        "P0550" to "Power steering pressure sensor",
        "P0560" to "System voltage malfunction",
        "P0562" to "System voltage low",
        "P0563" to "System voltage high",
        // ECM / trans — common on this platform.
        "P0605" to "ECM ROM error",
        "P0705" to "Trans range sensor (PNP switch)",
        "P0710" to "Trans fluid temp sensor",
        "P0720" to "Output speed sensor",
        "P0725" to "Engine speed input (TCM)",
        "P0740" to "Torque converter clutch solenoid",
        "P0744" to "Torque converter clutch intermittent",
        "P0745" to "Pressure control solenoid",
        "P1757" to "Front brake solenoid (RE5R05A)",
        // Network.
        "U0100" to "Lost communication with ECM",
        "U0101" to "Lost communication with TCM",
        "U1000" to "CAN communication fault (Nissan)",
        "U1001" to "CAN communication fault (Nissan)",
    )
}
