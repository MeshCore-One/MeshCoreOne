package one.meshcore.remotenode

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LPPDisplayTest {
    @Test
    fun everySensorTypeResolvesToALocalizedResource() {
        val resources = ApplicationProvider.getApplicationContext<Context>().resources
        val keys = LPPSensorType.entries.associateWith {
            resources.getResourceEntryName(LPPDisplay.sensorTypeResource(it))
        }
        assertEquals(LPPSensorType.entries.size, keys.values.toSet().size, "two sensor types share a key")
        assertTrue(
            keys.values.all { it.startsWith("remotenodes_remote_nodes_status_sensor_") },
            "unexpected key names: ${keys.values.sorted()}",
        )
    }

    @Test
    fun englishResourceValuesMatchTheSwiftSensorNames() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (type in LPPSensorType.entries) {
            val resId = LPPDisplay.sensorTypeResource(type)
            assertEquals(type.wireName, context.getString(resId), "values/strings.xml disagrees on $type")
        }
    }

    @Test
    fun formattedVoltageCurrentAndEnergyKeepThousandths() {
        val voltage = LPPDataPoint(1, LPPSensorType.VOLTAGE, LPPValue.FloatValue(3.88))
        val current = LPPDataPoint(1, LPPSensorType.CURRENT, LPPValue.FloatValue(1.25))
        val energy = LPPDataPoint(1, LPPSensorType.ENERGY, LPPValue.FloatValue(0.5))
        val analog = LPPDataPoint(1, LPPSensorType.ANALOG_INPUT, LPPValue.FloatValue(1.2))
        assertEquals("3.880 V", LPPDisplay.formattedValue(voltage))
        assertEquals("1.250 A", LPPDisplay.formattedValue(current))
        assertEquals("0.500 kWh", LPPDisplay.formattedValue(energy))
        assertEquals("1.200", LPPDisplay.formattedValue(analog))
    }

    @Test
    fun formattedHumidityAndPercentageSitAgainstTheUnit() {
        val humidity = LPPDataPoint(1, LPPSensorType.HUMIDITY, LPPValue.FloatValue(50.0))
        val percentage = LPPDataPoint(1, LPPSensorType.PERCENTAGE, LPPValue.Integer(85L))
        assertEquals("50.0%", LPPDisplay.formattedValue(humidity))
        assertEquals("85%", LPPDisplay.formattedValue(percentage))
    }

    @Test
    fun formattedPowerKeepsOneFractionDigit() {
        val power = LPPDataPoint(1, LPPSensorType.POWER, LPPValue.FloatValue(12.5))
        assertEquals("12.5 W", LPPDisplay.formattedValue(power))
    }

    @Test
    fun formattedDirectionSitsTheDegreeSignAgainstTheNumber() {
        val direction = LPPDataPoint(1, LPPSensorType.DIRECTION, LPPValue.FloatValue(90.4))
        assertEquals("90\u00B0", LPPDisplay.formattedValue(direction))
    }

    @Test
    fun formattedDecodedDirectionPrintsTheIntegerAlone() {
        val direction = LPPDataPoint(1, LPPSensorType.DIRECTION, LPPValue.Integer(180))
        assertEquals("180", LPPDisplay.formattedValue(direction))
    }

    @Test
    fun formattedDecodedLoadPrintsTheNumberAlone() {
        val load = LPPDataPoint(1, LPPSensorType.LOAD, LPPValue.FloatValue(1.25))
        assertEquals("1.250", LPPDisplay.formattedValue(load))
    }

    @Test
    fun formattedDecodedPowerFrequencyAndConcentrationPrintTheIntegerAlone() {
        val power = LPPDataPoint(1, LPPSensorType.POWER, LPPValue.Integer(12))
        val frequency = LPPDataPoint(1, LPPSensorType.FREQUENCY, LPPValue.Integer(440))
        val concentration = LPPDataPoint(1, LPPSensorType.CONCENTRATION, LPPValue.Integer(7))
        assertEquals(
            listOf("12", "440", "7"),
            listOf(
                LPPDisplay.formattedValue(power),
                LPPDisplay.formattedValue(frequency),
                LPPDisplay.formattedValue(concentration),
            ),
        )
    }

    @Test
    fun formattedTemperatureUsesLocaleUnits() {
        val point = LPPDataPoint(1, LPPSensorType.TEMPERATURE, LPPValue.FloatValue(25.0))
        assertEquals("25.0 °C", LPPDisplay.formattedValue(point, MeasurementSystem.METRIC))
        assertEquals("77.0 °F", LPPDisplay.formattedValue(point, MeasurementSystem.IMPERIAL))
    }

    @Test
    fun formattedRgbUsesAnRgbTuple() {
        val point = LPPDataPoint(1, LPPSensorType.COLOUR, LPPValue.Rgb(12, 34, 56))
        assertEquals("RGB(12, 34, 56)", LPPDisplay.formattedValue(point))
    }

    @Test
    fun formattedVector3UsesParentheses() {
        val point = LPPDataPoint(
            1,
            LPPSensorType.ACCELEROMETER,
            LPPValue.Vector3(0.12, -0.4, 1.0),
        )
        assertEquals("(0.12, -0.40, 1.00)", LPPDisplay.formattedValue(point))
    }

    @Test
    fun formattedGpsUsesFiveFractionDigits() {
        val point = LPPDataPoint(
            1,
            LPPSensorType.GPS,
            LPPValue.Gps(37.7749, -122.4194, 12.3),
        )
        assertEquals("37.77490, -122.41940 @ 12.3m", LPPDisplay.formattedValue(point))
    }
}
