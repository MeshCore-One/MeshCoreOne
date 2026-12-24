package one.meshcore.remotenode

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import one.meshcore.core.resources.R

object LPPDisplay {
    @Composable
    fun currentMeasurementSystem(): MeasurementSystem = MeasurementSystem.forLocaleRegion(LocalLocale.current.region)

    @Composable
    fun currentTelemetryLocale(): TelemetryLocale {
        val locale = LocalLocale.current
        return TelemetryLocale(locale.language, locale.region)
    }

    @Composable
    fun currentLengthSymbols(): LocalizedLengthSymbols = LocalizedLengthSymbols(
        kilometer = stringResource(R.string.android_unit_kilometer),
        meter = stringResource(R.string.android_unit_meter),
        mile = stringResource(R.string.android_unit_mile),
        foot = stringResource(R.string.android_unit_foot),
    )
    private const val DIGIT_ONE = 1
    private const val DIGIT_TWO = 2
    private const val DIGIT_FIVE = 5
    private const val PERCENT_UNIT = "%"

    @Composable
    fun typeLabel(point: LPPDataPoint): String = stringResource(sensorTypeResource(point.type))

    @StringRes fun sensorTypeResource(type: LPPSensorType): Int = when (type) {
        LPPSensorType.DIGITAL_INPUT,
        LPPSensorType.DIGITAL_OUTPUT,
        LPPSensorType.ANALOG_INPUT,
        LPPSensorType.ANALOG_OUTPUT,
        LPPSensorType.GENERIC_SENSOR,
        LPPSensorType.ILLUMINANCE,
        LPPSensorType.PRESENCE,
        LPPSensorType.TEMPERATURE,
        LPPSensorType.HUMIDITY,
        -> sensorResourceThroughHumidity(type)
        LPPSensorType.ACCELEROMETER,
        LPPSensorType.BAROMETER,
        LPPSensorType.VOLTAGE,
        LPPSensorType.CURRENT,
        LPPSensorType.FREQUENCY,
        LPPSensorType.PERCENTAGE,
        LPPSensorType.ALTITUDE,
        LPPSensorType.LOAD,
        LPPSensorType.CONCENTRATION,
        -> sensorResourceThroughConcentration(type)
        LPPSensorType.POWER -> R.string.remotenodes_remote_nodes_status_sensor_power
        LPPSensorType.DISTANCE -> R.string.remotenodes_remote_nodes_status_sensor_distance
        LPPSensorType.ENERGY -> R.string.remotenodes_remote_nodes_status_sensor_energy
        LPPSensorType.DIRECTION -> R.string.remotenodes_remote_nodes_status_sensor_direction
        LPPSensorType.UNIX_TIME -> R.string.remotenodes_remote_nodes_status_sensor_unix_time
        LPPSensorType.GYROMETER -> R.string.remotenodes_remote_nodes_status_sensor_gyrometer
        LPPSensorType.COLOUR -> R.string.remotenodes_remote_nodes_status_sensor_colour
        LPPSensorType.GPS -> R.string.remotenodes_remote_nodes_status_sensor_gps
        LPPSensorType.SWITCH_VALUE -> R.string.remotenodes_remote_nodes_status_sensor_switch_value
    }

    @StringRes private fun sensorResourceThroughHumidity(type: LPPSensorType): Int = when (type) {
        LPPSensorType.DIGITAL_INPUT -> R.string.remotenodes_remote_nodes_status_sensor_digital_input
        LPPSensorType.DIGITAL_OUTPUT -> R.string.remotenodes_remote_nodes_status_sensor_digital_output
        LPPSensorType.ANALOG_INPUT -> R.string.remotenodes_remote_nodes_status_sensor_analog_input
        LPPSensorType.ANALOG_OUTPUT -> R.string.remotenodes_remote_nodes_status_sensor_analog_output
        LPPSensorType.GENERIC_SENSOR -> R.string.remotenodes_remote_nodes_status_sensor_generic_sensor
        LPPSensorType.ILLUMINANCE -> R.string.remotenodes_remote_nodes_status_sensor_illuminance
        LPPSensorType.PRESENCE -> R.string.remotenodes_remote_nodes_status_sensor_presence
        LPPSensorType.TEMPERATURE -> R.string.remotenodes_remote_nodes_status_sensor_temperature
        LPPSensorType.HUMIDITY -> R.string.remotenodes_remote_nodes_status_sensor_humidity
        else -> error("Unhandled sensor type: $type")
    }

    @StringRes private fun sensorResourceThroughConcentration(type: LPPSensorType): Int = when (type) {
        LPPSensorType.ACCELEROMETER -> R.string.remotenodes_remote_nodes_status_sensor_accelerometer
        LPPSensorType.BAROMETER -> R.string.remotenodes_remote_nodes_status_sensor_barometer
        LPPSensorType.VOLTAGE -> R.string.remotenodes_remote_nodes_status_sensor_voltage
        LPPSensorType.CURRENT -> R.string.remotenodes_remote_nodes_status_sensor_current
        LPPSensorType.FREQUENCY -> R.string.remotenodes_remote_nodes_status_sensor_frequency
        LPPSensorType.PERCENTAGE -> R.string.remotenodes_remote_nodes_status_sensor_percentage
        LPPSensorType.ALTITUDE -> R.string.remotenodes_remote_nodes_status_sensor_altitude
        LPPSensorType.LOAD -> R.string.remotenodes_remote_nodes_status_sensor_load
        LPPSensorType.CONCENTRATION -> R.string.remotenodes_remote_nodes_status_sensor_concentration
        else -> error("Unhandled sensor type: $type")
    }

    fun formattedValue(
        point: LPPDataPoint,
        system: MeasurementSystem = MeasurementSystem.METRIC,
        symbols: LocalizedLengthSymbols = LocalizedLengthSymbols.LATIN,
    ): String = render(point, point.type.localizedUnitSymbol(system, symbols), symbols) { raw ->
        formatFixed(point.type.convertedValue(raw, system), point.type.displayFractionLength(system))
    }

    fun formattedValue(
        point: LPPDataPoint,
        locale: TelemetryLocale,
        symbols: LocalizedLengthSymbols = LocalizedLengthSymbols.LATIN,
    ): String = render(point, point.type.localizedUnitSymbol(locale, symbols), symbols) { raw ->
        val converted = point.type.convertedValue(raw, locale)
        val digits = point.type.displayFractionLength(locale)
        if (point.type.usesLocaleUnits()) {
            formatGroupedNumber(converted, digits, locale.language, locale.region)
        } else {
            formatFixed(converted, digits)
        }
    }

    private fun render(
        point: LPPDataPoint,
        unit: String,
        symbols: LocalizedLengthSymbols,
        formatFloat: (Double) -> String,
    ): String = when (val value = point.value) {
        is LPPValue.Digital -> if (value.value) "On" else "Off"
        is LPPValue.Integer -> if (
            point.type == LPPSensorType.ILLUMINANCE || point.type == LPPSensorType.PERCENTAGE
        ) {
            appendUnit(value.value.toString(), unit)
        } else {
            value.value.toString()
        }
        is LPPValue.FloatValue -> {
            val text = formatFloat(value.value)
            if (point.type == LPPSensorType.LOAD) text else appendUnit(text, unit)
        }
        is LPPValue.Vector3 ->
            "(${formatFixed(value.x, DIGIT_TWO)}, ${formatFixed(value.y, DIGIT_TWO)}, " +
                "${formatFixed(value.z, DIGIT_TWO)})"
        is LPPValue.Gps ->
            "${formatFixed(value.latitude, DIGIT_FIVE)}, ${formatFixed(value.longitude, DIGIT_FIVE)} " +
                "@ ${formatFixed(value.altitude, DIGIT_ONE)}${symbols.meter}"
        is LPPValue.Rgb -> "RGB(${value.red}, ${value.green}, ${value.blue})"
        is LPPValue.Timestamp -> formatAbbreviatedDateTime(value.epochSeconds)
    }

    private fun appendUnit(text: String, unit: String): String = when {
        unit.isEmpty() -> text
        unit == PERCENT_UNIT || unit == LPPSensorType.DIRECTION.unit -> text + unit
        else -> "$text $unit"
    }

    fun formatFixed(value: Double, fractionDigits: Int): String =
        one.meshcore.remotenode.formatFixed(value, fractionDigits)
}
