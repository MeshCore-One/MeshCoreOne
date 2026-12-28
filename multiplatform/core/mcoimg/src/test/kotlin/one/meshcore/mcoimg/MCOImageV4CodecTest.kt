package one.meshcore.mcoimg

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MCOImageV4CodecTest {
    @Test
    fun decodesEmptyVectorDocument() {
        val document = MCOImageV4Codec.decodeBody(byteArrayOf(0, 0, 0, 0))
        assertEquals(1, document.width)
        assertEquals(1, document.height)
        assertEquals(0, document.profile)
        assertTrue(document.figures.isEmpty())
    }

    @Test
    fun rejectsReservedModeAsUnsupported() {
        assertFailsWith<MCOImageCodecException.Unsupported> {
            MCOImageV4Codec.decodeBody(byteArrayOf(0, 2, 0))
        }
    }

    @Test
    fun rejectsTruncatedDocumentAsDamaged() {
        assertFailsWith<MCOImageCodecException.Damaged> {
            MCOImageV4Codec.decodeBody(byteArrayOf(0))
        }
    }

    @Test
    fun boundsZeroDeltaRepeatExpansionBeforeAllocating() {
        val supported = MCOImageV4Codec.decodeBody(repeatedDots(count = 4095))
        assertEquals(4096, supported.figures.size)
        val amplified = repeatedDots(count = 1 shl 30)
        assertTrue(amplified.size < 20)
        assertFailsWith<MCOImageCodecException.Unsupported> {
            MCOImageV4Codec.decodeBody(amplified)
        }
    }

    @Test
    fun boundsNestedGroupDepth() {
        assertEquals(1, MCOImageV4Codec.decodeBody(nestedGroups(depth = 64)).figures.size)
        assertFailsWith<MCOImageCodecException.Unsupported> {
            MCOImageV4Codec.decodeBody(nestedGroups(depth = 65))
        }
    }

    @Test
    fun boundsExpandedTextFiguresAndUtf16BudgetBeforeAllocating() {
        val sixtyFourTextFigures = MCOImageV4Codec.decodeBody(repeatedText("x", totalCount = 64))
        assertEquals(64, sixtyFourTextFigures.figures.size)

        assertFailsWith<MCOImageCodecException.Unsupported> {
            MCOImageV4Codec.decodeBody(repeatedText("x", totalCount = 65))
        }

        assertFailsWith<MCOImageCodecException.Unsupported> {
            MCOImageV4Codec.decodeBody(repeatedText("a".repeat(18), totalCount = 58))
        }

        val emptyRepeated = MCOImageV4Codec.decodeBody(repeatedText("", totalCount = 4))
        assertEquals(4, emptyRepeated.figures.size)
    }

    @Test
    fun taggedDartCommandFixtures() {
        val fixturesDir = File(requireNotNull(System.getProperty("mc1.servicesFixturesDir")))
        val file = fixturesDir.resolve("MCOimgV4Fixtures.json")
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        val fixtures = root.getValue("fixtures").jsonArray
        assertTrue(fixtures.size > 50)
        for (element in fixtures) {
            val fixture = element.jsonObject
            val encoded = fixture.getValue("bodyBase64").jsonPrimitive.content
            val body = Base64.getDecoder().decode(encoded)
            val failure = fixture["error"]?.jsonPrimitive?.content
            if (failure != null) {
                if (failure == "unsupported") {
                    assertFailsWith<MCOImageCodecException.Unsupported>("Body: $encoded") {
                        MCOImageV4Codec.decodeBody(body)
                    }
                } else {
                    assertFailsWith<MCOImageCodecException.Damaged>("Body: $encoded") {
                        MCOImageV4Codec.decodeBody(body)
                    }
                }
            } else {
                val actual = dumpDocument(MCOImageV4Codec.decodeBody(body))
                val expected = flattenExpectedGroups(fixture.getValue("document").jsonObject)
                assertEquals(canonicalize(expected), canonicalize(actual), "Body: $encoded")
            }
        }
    }

    private fun flattenExpectedGroups(document: JsonObject): JsonObject = JsonObject(
        document.mapValues { (key, value) ->
            if (key == "figures" && value is JsonArray) {
                JsonArray(flattenExpectedFigures(value))
            } else {
                value
            }
        },
    )

    private fun flattenExpectedFigures(figures: JsonArray): List<JsonElement> {
        val out = ArrayList<JsonElement>(figures.size)
        for (element in figures) {
            val obj = element.jsonObject
            if (obj["kind"]?.jsonPrimitive?.content == "group") {
                val children = obj["figures"]?.jsonArray
                if (children != null) {
                    out.addAll(flattenExpectedFigures(children))
                }
            } else {
                out.add(element)
            }
        }
        return out
    }

    private fun canonicalize(element: JsonElement): JsonElement = when (element) {
        is JsonObject ->
            JsonObject(element.entries.sortedBy { it.key }.associate { it.key to canonicalize(it.value) })
        is JsonArray -> JsonArray(element.map(::canonicalize))
        else -> element
    }

    private fun dumpDocument(doc: MCOImageV4Document): JsonObject = buildJsonObject {
        put("width", doc.width)
        put("height", doc.height)
        put("profile", doc.profile)
        put("backgroundColor", doc.backgroundColor?.let(::JsonPrimitive) ?: JsonNull)
        put("figures", buildJsonArray { doc.figures.forEach { add(dumpFigure(it, doc.width)) } })
        put("targetName", doc.targetName?.let(::JsonPrimitive) ?: JsonNull)
        put("replyTimestamp", doc.replyTimestamp?.let(::JsonPrimitive) ?: JsonNull)
    }

    private fun dumpStyle(style: MCOImageV4Style): JsonObject = buildJsonObject {
        put("fillColor", style.fillColor?.let(::JsonPrimitive) ?: JsonNull)
        put("strokeColor", style.strokeColor?.let(::JsonPrimitive) ?: JsonNull)
        put("strokeWidth", style.strokeWidth)
    }

    private fun dumpPoint(point: MCOImageV4Point): JsonArray = buildJsonArray {
        add(JsonPrimitive(point.x))
        add(JsonPrimitive(point.y))
    }

    private fun dumpFigure(figure: MCOImageFigure, canvasWidth: Int): JsonObject = buildJsonObject {
        put("style", dumpStyle(figure.style))
        when (figure) {
            is MCOImageFigure.Dot -> {
                put("kind", "dot")
                put("point", dumpPoint(figure.point))
            }
            is MCOImageFigure.Line -> {
                put("kind", "line")
                put("start", dumpPoint(figure.start))
                put("end", dumpPoint(figure.end))
            }
            is MCOImageFigure.Rectangle -> {
                put("kind", "rectangle")
                put("first", dumpPoint(figure.first))
                put("second", dumpPoint(figure.second))
                put("third", dumpPoint(figure.third))
            }
            is MCOImageFigure.Ellipse -> {
                put("kind", "ellipse")
                put("first", dumpPoint(figure.first))
                put("second", dumpPoint(figure.second))
                put("third", dumpPoint(figure.third))
            }
            is MCOImageFigure.Path -> {
                put("kind", "path")
                put("points", buildJsonArray { figure.points.forEach { add(dumpPoint(it)) } })
                put("closed", figure.closed)
            }
            is MCOImageFigure.Wave -> {
                put("kind", "wave")
                put("start", dumpPoint(figure.start))
                put("end", dumpPoint(figure.end))
                put("depth", figure.depth)
                put("closed", figure.closed)
            }
            is MCOImageFigure.Text -> {
                val resolvedWidth = figure.width ?: maxOf(1, minOf(canvasWidth, canvasWidth - figure.origin.x))
                put("kind", "text")
                put("origin", dumpPoint(figure.origin))
                put("width", resolvedWidth)
                put("alignment", figure.alignment)
                put("fontSize", figure.fontSize)
                put("text", figure.text)
            }
            is MCOImageFigure.Raster -> {
                put("kind", "raster")
                put("origin", dumpPoint(figure.origin))
                put("width", figure.image.width)
                put("height", figure.image.height)
                put("profile", figure.image.profile)
                put("pixels", buildJsonArray { figure.image.pixels.forEach { add(JsonPrimitive(it)) } })
                put("transparentColor", figure.image.transparentColor?.let(::JsonPrimitive) ?: JsonNull)
            }
        }
    }

    private fun repeatedText(value: String, totalCount: Int): ByteArray {
        val bits = FixtureBits()
        bits.text(value)
        val repeatCount = totalCount - 1
        if (repeatCount >= 2) {
            bits.put(15, 4)
            bits.put(12, 4)
            bits.put(1, 1)
            bits.put(1, 1)
            bits.put(0, 2)
            bits.put(0, 3)
            bits.put(0, 3)
            bits.compact(repeatCount - 2)
            bits.put(0, 1)
        }
        return bits.body()
    }

    private fun repeatedDots(count: Int): ByteArray {
        val bits = FixtureBits()
        bits.dot()
        bits.put(15, 4)
        bits.put(12, 4)
        bits.put(1, 1)
        bits.put(1, 1)
        bits.put(0, 2)
        bits.put(0, 3)
        bits.put(0, 3)
        bits.compact(count - 2)
        bits.put(0, 1)
        return bits.body()
    }

    private fun nestedGroups(depth: Int): ByteArray {
        val bits = FixtureBits()
        repeat(depth) {
            bits.put(15, 4)
            bits.put(13, 4)
            bits.compact(0)
        }
        bits.dot()
        return bits.body()
    }

    private class FixtureBits {
        private val bits = MutableList(15) { 0 }

        fun put(value: Int, count: Int) {
            for (shift in 0 until count) {
                bits.add((value ushr shift) and 1)
            }
        }

        fun compact(value: Int) {
            when {
                value <= 3 -> {
                    put(0, 1)
                    put(value, 2)
                }
                value <= 19 -> {
                    put(1, 2)
                    put(value - 4, 4)
                }
                value <= 275 -> {
                    put(3, 3)
                    put(value - 20, 8)
                }
                else -> {
                    put(7, 3)
                    var remaining = value
                    do {
                        val low = remaining and 0x7F
                        remaining = remaining ushr 7
                        put(low or if (remaining == 0) 0 else 0x80, 8)
                    } while (remaining != 0)
                }
            }
        }

        fun dot() {
            put(4, 4)
            put(1, 2)
            put(1, 2)
        }

        fun text(value: String) {
            put(15, 4)
            put(15, 4)
            put(0, 4)
            put(1, 2)
            put(1, 2)
            put(0, 3)
            val payload = byteArrayOf(0x23.toByte(), 0x90.toByte()) + value.encodeToByteArray()
            val bitLength = payload.size * 8
            compact(bitLength)
            for (index in 0 until bitLength) {
                val bit = ((payload[index / 8].toInt() ushr (7 - index % 8)) and 1)
                put(bit, 1)
            }
        }

        fun body(): ByteArray {
            put(0, 4)
            val bytes = ByteArray((bits.size + 7) / 8)
            bits.forEachIndexed { index, bit ->
                if (bit != 0) {
                    val i = index / 8
                    bytes[i] = (bytes[i].toInt() or (1 shl (index % 8))).toByte()
                }
            }
            return byteArrayOf(0) + bytes
        }
    }
}
