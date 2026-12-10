package com.orion.emu.ui

import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

/** The positional astronomy behind the sky on Orion's screens. Angles are in radians unless a name says otherwise. */
object Astronomy {

    const val DEG = PI / 180.0

    /** A star as the catalogues list it: J2000 place, visual magnitude, B−V colour index and distance in light years. */
    class Star(val name: String, raDegrees: Double, decDegrees: Double, val magnitude: Double, val colourIndex: Double, val lightYears: Double) {
        val ra = raDegrees * DEG
        val dec = decDegrees * DEG
    }

    class Observer(val latitude: Double, val longitudeEast: Double, val place: String)

    class Horizontal(val altitude: Double, val azimuth: Double, val hourAngle: Double)

    fun julianDay(unixMillis: Long): Double = unixMillis / 86_400_000.0 + 2440587.5

    /** Greenwich mean sidereal time (IAU 1982, as given by Meeus, formula 12.4). */
    fun siderealTime(julianDay: Double): Double {
        val days = julianDay - 2451545.0
        val centuries = days / 36525.0
        val degrees = 280.46061837 + 360.98564736629 * days + 0.000387933 * centuries * centuries - centuries * centuries * centuries / 38710000.0
        return wrap(degrees * DEG)
    }

    /** The J2000 place carried to the date by the annual precession in right ascension and declination. */
    fun precessed(ra: Double, dec: Double, julianDay: Double): Pair<Double, Double> {
        val years = (julianDay - 2451545.0) / 365.25
        val m = 3.07496 * 15.0 / 3600.0 * DEG
        val nRa = 1.33621 * 15.0 / 3600.0 * DEG
        val nDec = 20.0431 / 3600.0 * DEG
        return (ra + (m + nRa * sin(ra) * tan(dec)) * years) to (dec + nDec * cos(ra) * years)
    }

    /** Where in the observer's sky something at [ra], [dec] stands. Azimuth is counted from north through east. */
    fun horizontal(ra: Double, dec: Double, julianDay: Double, observer: Observer): Horizontal {
        val hour = signed(siderealTime(julianDay) + observer.longitudeEast - ra)
        val lat = observer.latitude
        val altitude = asin((sin(lat) * sin(dec) + cos(lat) * cos(dec) * cos(hour)).coerceIn(-1.0, 1.0))
        val azimuth = wrap(atan2(-cos(dec) * sin(hour), sin(dec) * cos(lat) - cos(dec) * cos(hour) * sin(lat)))
        return Horizontal(altitude, azimuth, hour)
    }

    /** The angle between the directions to the celestial pole and to the zenith: how far the sky's picture is turned. */
    fun parallacticAngle(hourAngle: Double, dec: Double, latitude: Double): Double =
        atan2(sin(hourAngle), tan(latitude) * cos(dec) - sin(dec) * cos(hourAngle))

    /** Air mass along the line of sight (Kasten and Young, 1989); only for what is above the horizon. */
    fun airMass(altitude: Double): Double {
        val degrees = (altitude / DEG).coerceAtLeast(0.0)
        return 1.0 / (sin(degrees * DEG) + 0.50572 * (degrees + 6.07995).pow(-1.6364))
    }

    /** Surface temperature from the colour index (Ballesteros, 2012). */
    fun temperature(colourIndex: Double): Double = 4600.0 * (1.0 / (0.92 * colourIndex + 1.7) + 1.0 / (0.92 * colourIndex + 0.62))

    /**
     * The gnomonic projection about the point [ra0], [dec0]: x grows to the east and y to the north, in units of the
     * distance to the picture plane.
     */
    fun project(ra: Double, dec: Double, ra0: Double, dec0: Double): Pair<Double, Double> {
        val c = sin(dec0) * sin(dec) + cos(dec0) * cos(dec) * cos(ra - ra0)
        return cos(dec) * sin(ra - ra0) / c to (cos(dec0) * sin(dec) - sin(dec0) * cos(dec) * cos(ra - ra0)) / c
    }

    private const val OBLIQUITY = 23.4393 * DEG

    /**
     * Annual parallax: as the Earth goes round the Sun a star traces an ellipse about its place, [size] wide along the
     * ecliptic and flattened by the sine of the star's ecliptic latitude. [sun] is the Sun's ecliptic longitude.
     */
    fun parallaxShift(ra: Double, dec: Double, size: Double, sun: Double): Pair<Double, Double> {
        val beta = asin(sin(dec) * cos(OBLIQUITY) - cos(dec) * sin(OBLIQUITY) * sin(ra))
        val lambda = atan2(sin(ra) * cos(OBLIQUITY) + tan(dec) * sin(OBLIQUITY), cos(ra))
        val l = lambda - size * sin(sun - lambda) / cos(beta)
        val b = beta - size * sin(beta) * cos(sun - lambda)
        val newDec = asin(sin(b) * cos(OBLIQUITY) + cos(b) * sin(OBLIQUITY) * sin(l))
        val newRa = atan2(sin(l) * cos(OBLIQUITY) - tan(b) * sin(OBLIQUITY), cos(l))
        return signed(newRa - ra) to (newDec - dec)
    }

    /**
     * Milliseconds from [julianDay] until the object next rises (or sets, with [rising] false), allowing 34 minutes of
     * refraction; null where it never crosses the horizon.
     */
    fun untilHorizon(ra: Double, dec: Double, julianDay: Double, observer: Observer, rising: Boolean): Long? {
        val lat = observer.latitude
        val cosine = (sin(-0.5667 * DEG) - sin(lat) * sin(dec)) / (cos(lat) * cos(dec))
        if (cosine < -1.0 || cosine > 1.0) return null
        val wanted = if (rising) -acos(cosine) else acos(cosine)
        val now = horizontal(ra, dec, julianDay, observer).hourAngle
        val turns = wrap(wanted - now) / (2 * PI)
        return (turns * SIDEREAL_DAY).toLong()
    }

    /** One turn of the Earth against the stars, in milliseconds. */
    const val SIDEREAL_DAY = 86_164_091.0

    fun wrap(angle: Double): Double = angle - 2 * PI * floor(angle / (2 * PI))

    fun signed(angle: Double): Double = wrap(angle + PI) - PI

    /**
     * Roughly where the phone is, from its time zone alone, so that no location permission is needed. Zones that are not
     * listed get the longitude of their clock and a middle latitude.
     */
    fun observer(zone: TimeZone = TimeZone.getDefault()): Observer {
        val id = zone.id
        val known = PLACES[id]
        val city = id.substringAfterLast('/').replace('_', ' ')
        if (known != null) return Observer(known.first * DEG, known.second * DEG, city)
        val longitude = zone.rawOffset / 3_600_000.0 * 15.0
        val latitude = if (id.startsWith("Australia/") || id.startsWith("Pacific/")) -30.0 else 30.0
        return Observer(latitude * DEG, longitude * DEG, city)
    }

    private val PLACES: Map<String, Pair<Double, Double>> = mapOf(
        "Asia/Kolkata" to (22.57 to 88.36), "Asia/Calcutta" to (22.57 to 88.36), "Asia/Colombo" to (6.93 to 79.85),
        "Asia/Karachi" to (24.86 to 67.01), "Asia/Dhaka" to (23.81 to 90.41), "Asia/Kathmandu" to (27.72 to 85.32),
        "Asia/Dubai" to (25.2 to 55.27), "Asia/Riyadh" to (24.71 to 46.68), "Asia/Tehran" to (35.69 to 51.39),
        "Asia/Tashkent" to (41.3 to 69.24), "Asia/Bangkok" to (13.76 to 100.5), "Asia/Ho_Chi_Minh" to (10.82 to 106.63),
        "Asia/Jakarta" to (-6.21 to 106.85), "Asia/Singapore" to (1.35 to 103.82), "Asia/Kuala_Lumpur" to (3.14 to 101.69),
        "Asia/Manila" to (14.6 to 120.98), "Asia/Hong_Kong" to (22.32 to 114.17), "Asia/Shanghai" to (31.23 to 121.47),
        "Asia/Taipei" to (25.03 to 121.57), "Asia/Seoul" to (37.57 to 126.98), "Asia/Tokyo" to (35.68 to 139.69),
        "Europe/London" to (51.51 to -0.13), "Europe/Paris" to (48.86 to 2.35), "Europe/Berlin" to (52.52 to 13.41),
        "Europe/Madrid" to (40.42 to -3.7), "Europe/Rome" to (41.9 to 12.5), "Europe/Warsaw" to (52.23 to 21.01),
        "Europe/Kyiv" to (50.45 to 30.52), "Europe/Istanbul" to (41.01 to 28.98), "Europe/Moscow" to (55.76 to 37.62),
        "Africa/Cairo" to (30.04 to 31.24), "Africa/Lagos" to (6.52 to 3.38), "Africa/Nairobi" to (-1.29 to 36.82),
        "Africa/Johannesburg" to (-26.2 to 28.05), "America/New_York" to (40.71 to -74.01), "America/Chicago" to (41.88 to -87.63),
        "America/Denver" to (39.74 to -104.99), "America/Los_Angeles" to (34.05 to -118.24), "America/Toronto" to (43.65 to -79.38),
        "America/Mexico_City" to (19.43 to -99.13), "America/Bogota" to (4.71 to -74.07), "America/Lima" to (-12.05 to -77.04),
        "America/Santiago" to (-33.45 to -70.67), "America/Sao_Paulo" to (-23.55 to -46.63),
        "America/Argentina/Buenos_Aires" to (-34.6 to -58.38), "Australia/Sydney" to (-33.87 to 151.21),
        "Australia/Melbourne" to (-37.81 to 144.96), "Australia/Perth" to (-31.95 to 115.86), "Pacific/Auckland" to (-36.85 to 174.76),
    )
}
