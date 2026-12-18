package com.obdcarinfo.app.obd

/** Works out make, model year and (for some VW Group cars) model from a VIN. */
object Vin {
    data class Info(val make: String?, val model: String?, val year: Int?)

    private val WMI3 = mapOf(
        "WVW" to "Volkswagen", "WVG" to "Volkswagen", "WV1" to "Volkswagen", "WV2" to "Volkswagen",
        "WAU" to "Audi", "WUA" to "Audi", "TRU" to "Audi", "TMB" to "Škoda", "VSS" to "SEAT",
        "WBA" to "BMW", "WBS" to "BMW", "WBY" to "BMW", "WMW" to "MINI",
        "WDD" to "Mercedes-Benz", "WDB" to "Mercedes-Benz", "W1K" to "Mercedes-Benz", "W1N" to "Mercedes-Benz",
        "WF0" to "Ford", "W0L" to "Opel", "W0V" to "Opel", "WP0" to "Porsche", "WP1" to "Porsche",
        "VF1" to "Renault", "VF3" to "Peugeot", "VF7" to "Citroën", "ZFA" to "Fiat", "ZAR" to "Alfa Romeo",
        "SAL" to "Land Rover", "SAJ" to "Jaguar", "YV1" to "Volvo", "YS3" to "Saab",
        "KMH" to "Hyundai", "TMA" to "Hyundai", "KNA" to "Kia", "KND" to "Kia", "U5Y" to "Kia",
        "JMZ" to "Mazda", "JMB" to "Mitsubishi", "JF1" to "Subaru", "JHM" to "Honda", "SHH" to "Honda",
        "VNK" to "Toyota", "SB1" to "Toyota", "NMT" to "Toyota",
    )
    private val WMI2 = mapOf(
        "JT" to "Toyota", "JN" to "Nissan", "SJ" to "Nissan", "JH" to "Honda", "JS" to "Suzuki", "TS" to "Suzuki",
        "1G" to "General Motors", "1F" to "Ford", "1C" to "Chrysler", "5Y" to "Tesla",
    )

    /** VIN characters 7–8 on Volkswagen Group cars; only codes we're confident about. */
    private val VW_MODELS = mapOf("5N" to "Tiguan", "AU" to "Golf", "AW" to "Polo", "3G" to "Passat", "A1" to "T-Roc")

    private const val YEAR_CODES = "ABCDEFGHJKLMNPRSTVWXY" // 2010–2030

    fun decode(vin: String): Info {
        val v = vin.uppercase()
        val make = WMI3[v.take(3)] ?: WMI2[v.take(2)]
        val model = if (make == "Volkswagen" && v.length >= 8) VW_MODELS[v.substring(6, 8)] else null
        val yc = v.getOrNull(9)
        val year = when {
            yc == null -> null
            yc.isDigit() && yc != '0' -> 2000 + (yc - '0')
            YEAR_CODES.indexOf(yc) >= 0 -> 2010 + YEAR_CODES.indexOf(yc)
            else -> null
        }
        return Info(make, model, year)
    }
}
