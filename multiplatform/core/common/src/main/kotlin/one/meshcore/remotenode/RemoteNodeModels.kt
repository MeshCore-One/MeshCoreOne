package one.meshcore.remotenode

import androidx.compose.runtime.Immutable
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonContentPolymorphicSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.map.localeUsesMetric

enum class MeasurementSystem {
    METRIC,
    IMPERIAL,
    ;

    companion object {
        fun forLocaleRegion(region: String): MeasurementSystem = if (localeUsesMetric(region)) METRIC else IMPERIAL
    }
}

// wireName matches English display labels; jsonWireName matches the v3 backup JSON schema.
@Immutable
@Serializable(with = LPPSensorTypeRawSerializer::class)
enum class LPPSensorType(val raw: Int, val wireName: String, val unit: String, val jsonWireName: String) {
    DIGITAL_INPUT(0, "Digital Input", "", "digitalInput"),
    DIGITAL_OUTPUT(1, "Digital Output", "", "digitalOutput"),
    ANALOG_INPUT(2, "Analog Input", "", "analogInput"),
    ANALOG_OUTPUT(3, "Analog Output", "", "analogOutput"),
    GENERIC_SENSOR(100, "Sensor", "", "genericSensor"),
    ILLUMINANCE(101, "Illuminance", "lux", "illuminance"),
    PRESENCE(102, "Presence", "", "presence"),
    TEMPERATURE(103, "Temperature", "°C", "temperature"),
    HUMIDITY(104, "Humidity", "%", "humidity"),
    ACCELEROMETER(113, "Accelerometer", "", "accelerometer"),
    BAROMETER(115, "Pressure", "hPa", "barometer"),
    VOLTAGE(116, "Voltage", "V", "voltage"),
    CURRENT(117, "Current", "A", "current"),
    FREQUENCY(118, "Frequency", "Hz", "frequency"),
    PERCENTAGE(120, "Percentage", "%", "percentage"),
    ALTITUDE(121, "Altitude", "m", "altitude"),
    LOAD(122, "Load", "kg", "load"),
    CONCENTRATION(125, "Concentration", "ppm", "concentration"),
    POWER(128, "Power", "W", "power"),
    DISTANCE(130, "Distance", "m", "distance"),
    ENERGY(131, "Energy", "kWh", "energy"),
    DIRECTION(132, "Direction", "°", "direction"),
    UNIX_TIME(133, "Time", "", "unixTime"),
    GYROMETER(134, "Gyrometer", "", "gyrometer"),
    COLOUR(135, "Colour", "", "colour"),
    GPS(136, "GPS", "", "gps"),
    SWITCH_VALUE(142, "Switch", "", "switchValue"),
    ;

    val chartSortPriority: Int
        get() = if (this == VOLTAGE) 0 else 1

    fun convertedValue(siValue: Double, system: MeasurementSystem): Double {
        if (system == MeasurementSystem.METRIC) return siValue
        return when (this) {
            TEMPERATURE -> siValue * CELSIUS_TO_FAHRENHEIT_SCALE + CELSIUS_TO_FAHRENHEIT_OFFSET
            BAROMETER -> siValue * HECTOPASCAL_PASCALS / INCH_OF_MERCURY_PASCALS
            ALTITUDE, DISTANCE -> siValue / FOOT_METERS
            else -> siValue
        }
    }

    fun localizedUnitSymbol(
        system: MeasurementSystem,
        lengthSymbols: LocalizedLengthSymbols = LocalizedLengthSymbols.LATIN,
    ): String {
        if (system == MeasurementSystem.METRIC || !isLocaleSensitive) {
            return when (this) {
                ALTITUDE, DISTANCE -> lengthSymbols.meter
                else -> unit
            }
        }
        return when (this) {
            TEMPERATURE -> "°F"
            BAROMETER -> "inHg"
            ALTITUDE, DISTANCE -> lengthSymbols.foot
            else -> unit
        }
    }

    fun convertedFractionLength(system: MeasurementSystem): Int {
        if (system == MeasurementSystem.IMPERIAL && isLocaleSensitive) {
            return when (this) {
                TEMPERATURE -> 1
                BAROMETER -> 2
                ALTITUDE -> 0
                DISTANCE -> 1
                else -> 1
            }
        }
        return when (this) {
            TEMPERATURE, BAROMETER, ALTITUDE -> 1
            DISTANCE -> DISTANCE_FRACTION_DIGITS
            else -> 1
        }
    }

    fun displayFractionLength(system: MeasurementSystem): Int = when (this) {
        TEMPERATURE, BAROMETER, ALTITUDE, DISTANCE -> convertedFractionLength(system)
        HUMIDITY, POWER, FREQUENCY -> TENTHS_FRACTION_DIGITS
        DIRECTION -> WHOLE_FRACTION_DIGITS
        else -> SI_FIXED_FRACTION_DIGITS
    }

    private val isLocaleSensitive: Boolean
        get() = this == TEMPERATURE || this == BAROMETER || this == ALTITUDE || this == DISTANCE

    companion object {
        const val DISTANCE_FRACTION_DIGITS = 3
        private const val SI_FIXED_FRACTION_DIGITS = 3
        private const val TENTHS_FRACTION_DIGITS = 1
        private const val WHOLE_FRACTION_DIGITS = 0
        const val CELSIUS_TO_FAHRENHEIT_SCALE = 9.0 / 5.0
        const val CELSIUS_TO_FAHRENHEIT_OFFSET = 32.0
        const val FOOT_METERS = 0.3048
        const val HECTOPASCAL_PASCALS = 100.0
        const val INCH_OF_MERCURY_PASCALS = 3386.39

        const val MILLIMETER_OF_MERCURY_PASCALS = 133.322

        fun fromRaw(raw: Int): LPPSensorType? = entries.firstOrNull { it.raw == raw }

        fun fromName(wireName: String): LPPSensorType? = entries.firstOrNull { it.wireName == wireName }
    }
}

@Immutable
enum class SnapshotSampleKind(val wireName: String) {
    STATUS("status"),
    TELEMETRY("telemetry"),
    NEIGHBORS("neighbors"),
    LOCATION_FIX("locationFix"),
}

@Immutable
data class NodeStatusSnapshotHistory(val snapshots: List<NodeStatusSnapshotDto>, val hasAnyHistory: Boolean)

@Serializable(with = LPPValueSerializer::class)
sealed interface LPPValue {
    @Serializable
    data class Digital(val value: Boolean) : LPPValue

    @Serializable
    data class Integer(val value: Long) : LPPValue

    @Serializable
    data class FloatValue(val value: Double) : LPPValue

    @Serializable
    data class Vector3(val x: Double, val y: Double, val z: Double) : LPPValue

    @Serializable
    data class Gps(val latitude: Double, val longitude: Double, val altitude: Double) : LPPValue

    @Serializable
    data class Rgb(val red: Int, val green: Int, val blue: Int) : LPPValue

    @Serializable
    data class Timestamp(@SerialName("value") val epochSeconds: Long) : LPPValue
}

@Serializable
data class LPPDataPoint(val channel: Int, @SerialName("typeRawValue") val type: LPPSensorType, val value: LPPValue)

internal object LPPSensorTypeRawSerializer : KSerializer<LPPSensorType> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("one.meshcore.remotenode.LPPSensorType", PrimitiveKind.INT)

    override fun deserialize(decoder: Decoder): LPPSensorType {
        val raw = decoder.decodeInt()
        return LPPSensorType.fromRaw(raw) ?: throw SerializationException("unknown LPP sensor type: $raw")
    }

    override fun serialize(encoder: Encoder, value: LPPSensorType) = encoder.encodeInt(value.raw)
}

internal object LPPValueSerializer : JsonContentPolymorphicSerializer<LPPValue>(LPPValue::class) {
    override fun selectDeserializer(element: JsonElement): DeserializationStrategy<LPPValue> =
        when (val kind = element.jsonObject["kind"]?.jsonPrimitive?.content) {
            "digital" -> LPPValue.Digital.serializer()
            "integer" -> LPPValue.Integer.serializer()
            "float" -> LPPValue.FloatValue.serializer()
            "vector3" -> LPPValue.Vector3.serializer()
            "gps" -> LPPValue.Gps.serializer()
            "rgb" -> LPPValue.Rgb.serializer()
            "timestamp" -> LPPValue.Timestamp.serializer()
            else -> throw SerializationException("unknown LPP value kind: $kind")
        }
}

private enum class TemperaturePreference { CELSIUS, FAHRENHEIT }

private enum class PressurePreference {
    HECTOPASCAL,
    MILLIBAR,
    INCHES_OF_MERCURY,
    MILLIMETERS_OF_MERCURY,
}

private enum class LengthPreference { METERS, FEET }

private val FAHRENHEIT_REGIONS = setOf("US")
private val FEET_REGIONS = setOf("US", "GB")
private val INCHES_OF_MERCURY_REGIONS = setOf("US")
private val MILLIBAR_REGIONS = setOf("BR", "EG", "GB", "IL", "TH")
private val MILLIMETERS_OF_MERCURY_REGIONS = setOf("MX", "RU")

private const val STANDARD_FRACTION_DIGITS = 1
private const val BAROMETER_INHG_FRACTION_DIGITS = 2
private const val BAROMETER_MMHG_FRACTION_DIGITS = 0
private const val CONVERTED_ALTITUDE_FRACTION_DIGITS = 0
private const val CONVERTED_DISTANCE_FRACTION_DIGITS = 1
private const val FAHRENHEIT_SYMBOL = "°F"
private const val INHG_SYMBOL = "inHg"
private const val MBAR_SYMBOL = "mbar"
private const val MMHG_SYMBOL = "mmHg"
private const val RUSSIAN_LANGUAGE = "ru"
private const val ENGLISH_LANGUAGE = "en"
private const val UNKNOWN_LANGUAGE = "und"
private const val UNITED_STATES_REGION = "US"
private const val RUSSIA_REGION = "RU"

fun LPPSensorType.usesLocaleUnits(): Boolean = when (this) {
    LPPSensorType.TEMPERATURE,
    LPPSensorType.BAROMETER,
    LPPSensorType.ALTITUDE,
    LPPSensorType.DISTANCE,
    -> true
    else -> false
}

fun LPPSensorType.convertedValue(siValue: Double, locale: TelemetryLocale): Double = when (this) {
    LPPSensorType.TEMPERATURE -> convertTemperature(siValue, locale)
    LPPSensorType.BAROMETER -> convertPressure(siValue, locale)
    LPPSensorType.ALTITUDE, LPPSensorType.DISTANCE -> convertLength(siValue, locale)
    else -> siValue
}

fun LPPSensorType.localizedUnitSymbol(
    locale: TelemetryLocale,
    lengthSymbols: LocalizedLengthSymbols = LocalizedLengthSymbols.LATIN,
): String {
    if (!usesLocaleUnits()) return unit
    return when (this) {
        LPPSensorType.TEMPERATURE -> temperatureSymbol(locale)
        LPPSensorType.BAROMETER -> pressureSymbol(locale)
        LPPSensorType.ALTITUDE, LPPSensorType.DISTANCE -> lengthSymbol(locale, lengthSymbols)
        else -> unit
    }
}

fun LPPSensorType.convertedFractionLength(locale: TelemetryLocale): Int {
    if (!isConverted(locale)) {
        return when (this) {
            LPPSensorType.DISTANCE -> LPPSensorType.DISTANCE_FRACTION_DIGITS
            else -> STANDARD_FRACTION_DIGITS
        }
    }
    return when (this) {
        LPPSensorType.BAROMETER -> barometerFractionLength(locale)
        LPPSensorType.ALTITUDE -> CONVERTED_ALTITUDE_FRACTION_DIGITS
        LPPSensorType.DISTANCE -> CONVERTED_DISTANCE_FRACTION_DIGITS
        else -> STANDARD_FRACTION_DIGITS
    }
}

fun LPPSensorType.displayFractionLength(locale: TelemetryLocale): Int = when (this) {
    LPPSensorType.TEMPERATURE,
    LPPSensorType.BAROMETER,
    LPPSensorType.ALTITUDE,
    LPPSensorType.DISTANCE,
    -> convertedFractionLength(locale)
    else -> displayFractionLength(MeasurementSystem.METRIC)
}

private fun LPPSensorType.isConverted(locale: TelemetryLocale): Boolean = when (this) {
    LPPSensorType.TEMPERATURE -> temperaturePreference(locale) == TemperaturePreference.FAHRENHEIT
    LPPSensorType.BAROMETER -> pressurePreference(locale) != PressurePreference.HECTOPASCAL
    LPPSensorType.ALTITUDE, LPPSensorType.DISTANCE -> lengthPreference(locale) == LengthPreference.FEET
    else -> false
}

private fun convertTemperature(siValue: Double, locale: TelemetryLocale): Double =
    if (temperaturePreference(locale) == TemperaturePreference.FAHRENHEIT) {
        siValue * LPPSensorType.CELSIUS_TO_FAHRENHEIT_SCALE + LPPSensorType.CELSIUS_TO_FAHRENHEIT_OFFSET
    } else {
        siValue
    }

private fun convertPressure(siValue: Double, locale: TelemetryLocale): Double = when (pressurePreference(locale)) {
    PressurePreference.INCHES_OF_MERCURY ->
        siValue * LPPSensorType.HECTOPASCAL_PASCALS / LPPSensorType.INCH_OF_MERCURY_PASCALS
    PressurePreference.MILLIMETERS_OF_MERCURY ->
        siValue * LPPSensorType.HECTOPASCAL_PASCALS / LPPSensorType.MILLIMETER_OF_MERCURY_PASCALS
    PressurePreference.HECTOPASCAL, PressurePreference.MILLIBAR -> siValue
}

private fun convertLength(siValue: Double, locale: TelemetryLocale): Double =
    if (lengthPreference(locale) == LengthPreference.FEET) {
        siValue / LPPSensorType.FOOT_METERS
    } else {
        siValue
    }

private fun temperatureSymbol(locale: TelemetryLocale): String =
    if (temperaturePreference(locale) == TemperaturePreference.FAHRENHEIT) {
        FAHRENHEIT_SYMBOL
    } else {
        LPPSensorType.TEMPERATURE.unit
    }

private fun pressureSymbol(locale: TelemetryLocale): String = when (pressurePreference(locale)) {
    PressurePreference.INCHES_OF_MERCURY -> INHG_SYMBOL
    PressurePreference.MILLIBAR -> MBAR_SYMBOL
    PressurePreference.MILLIMETERS_OF_MERCURY -> MMHG_SYMBOL
    PressurePreference.HECTOPASCAL -> LPPSensorType.BAROMETER.unit
}

private fun lengthSymbol(locale: TelemetryLocale, lengthSymbols: LocalizedLengthSymbols): String =
    if (lengthPreference(locale) == LengthPreference.FEET) lengthSymbols.foot else lengthSymbols.meter

private fun barometerFractionLength(locale: TelemetryLocale): Int = when (pressurePreference(locale)) {
    PressurePreference.INCHES_OF_MERCURY -> BAROMETER_INHG_FRACTION_DIGITS
    PressurePreference.MILLIMETERS_OF_MERCURY -> BAROMETER_MMHG_FRACTION_DIGITS
    PressurePreference.HECTOPASCAL, PressurePreference.MILLIBAR -> STANDARD_FRACTION_DIGITS
}

private fun temperaturePreference(locale: TelemetryLocale): TemperaturePreference =
    if (resolvedRegion(locale) in FAHRENHEIT_REGIONS) {
        TemperaturePreference.FAHRENHEIT
    } else {
        TemperaturePreference.CELSIUS
    }

private fun lengthPreference(locale: TelemetryLocale): LengthPreference =
    if (resolvedRegion(locale) in FEET_REGIONS) LengthPreference.FEET else LengthPreference.METERS

private fun pressurePreference(locale: TelemetryLocale): PressurePreference {
    val region = resolvedRegion(locale)
    return when {
        region in INCHES_OF_MERCURY_REGIONS -> PressurePreference.INCHES_OF_MERCURY
        region in MILLIBAR_REGIONS -> PressurePreference.MILLIBAR
        region in MILLIMETERS_OF_MERCURY_REGIONS -> PressurePreference.MILLIMETERS_OF_MERCURY
        else -> PressurePreference.HECTOPASCAL
    }
}

private fun resolvedRegion(locale: TelemetryLocale): String {
    val region = locale.region.trim().uppercase()
    if (region.isNotEmpty()) return region
    return when (locale.language.trim().lowercase()) {
        RUSSIAN_LANGUAGE -> RUSSIA_REGION
        ENGLISH_LANGUAGE, UNKNOWN_LANGUAGE, "" -> UNITED_STATES_REGION
        else -> ""
    }
}
