package coredevices.pebble.battery

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeartbeatDecoderTest {
    private fun payload(name: String): ByteArray = heartbeatFixtures.single { it.name == name }.payloadHex.hexToBytes()

    private fun decodedSample(name: String): BatterySample =
        assertIs<HeartbeatDecodeResult.Decoded>(HeartbeatDecoder.decode(payload(name)), name).sample

    private fun layout(id: String): HeartbeatLayout = HeartbeatLayouts.tagged.single { it.id == id }

    @Test
    fun everyFixtureDecodesAsExpected() {
        for (fixture in heartbeatFixtures) {
            val result = HeartbeatDecoder.decode(fixture.payloadHex.hexToBytes())
            val expected = fixture.expected
            if (expected != null) {
                assertEquals(HeartbeatDecodeResult.Decoded(expected), result, fixture.name)
            } else {
                val skipped = assertIs<HeartbeatDecodeResult.Skipped>(result, fixture.name)
                assertTrue(skipped.reason.contains(fixture.skipReason.orEmpty()), "${fixture.name}: ${skipped.reason}")
            }
        }
    }

    @Test
    fun everyTaggedLayoutHasAGoldenRecord() {
        for (layout in HeartbeatLayouts.tagged) {
            assertEquals(layout.id, decodedSample("layout_${layout.id}").layoutId)
        }
    }

    @Test
    fun everyReleaseTagMapsToATaggedLayout() {
        val ids = HeartbeatLayouts.tagged.map { it.id }.toSet()
        for ((tag, id) in HeartbeatLayouts.tagToLayout) {
            assertTrue(id in ids, "$tag -> $id")
        }
    }

    @Test
    fun unpackedV1S336HasNoSocDrop() {
        assertFalse(layout("v1_s336").packed)
        val sample = decodedSample("layout_v1_s336")
        assertNull(sample.socDropPct)
        assertNull(sample.fwVersion)
        assertEquals(87.34, sample.socPct)
        assertEquals(-0.037, sample.voltageDeltaV)
    }

    @Test
    fun readsPackedAndUnpackedHeaders() {
        assertFalse(layout("v1_s560").packed)
        assertTrue(layout("v1_s507").packed)
        assertEquals(1_780_000_000L + 9 * 3600, decodedSample("layout_v1_s560").timestampSec)
        assertEquals(1_780_000_000L + 10 * 3600, decodedSample("layout_v1_s507").timestampSec)
    }

    @Test
    fun readsSignedInt32AndUnsignedUint32() {
        val extremes = decodedSample("int32_and_uint32_extremes")
        assertEquals(-2_000_000.0, extremes.voltageDeltaV)
        assertEquals(-0.001, extremes.temperatureC)
        assertEquals(4_294_967_295L, extremes.timeToEmptySec)
        val sample = decodedSample("layout_v3_s573")
        assertEquals(2_500_000_019L, sample.chargeTimeMs)
        assertEquals(3_000_000_019L, sample.timeToEmptySec)
        assertEquals(-5.003, sample.temperatureC)
        assertEquals(-18000, sample.utcOffsetSec)
    }

    @Test
    fun missingBatteryDataYieldsNulls() {
        val sample = decodedSample("no_battery_data")
        assertNull(sample.socPct)
        assertNull(sample.socDropPct)
        assertNull(sample.voltageV)
        assertNull(sample.voltageDeltaV)
        assertNull(sample.socMinPct)
        assertNull(sample.temperatureC)
        assertNull(sample.timeToEmptySec)
        assertEquals(1000L, sample.chargeTimeMs)
        assertEquals(3_600_000L, sample.dischargeTimeMs)
        assertEquals(0.0, decodedSample("soc_zero_with_voltage").socPct)
    }

    @Test
    fun devLayoutRecordsAreNeverDecoded() {
        for (dev in HeartbeatLayouts.devOnly) {
            val overlapping = HeartbeatLayouts.tagged.filter {
                it.recordVersion == dev.recordVersion && it.totalSize == dev.totalSize
            }
            val names = listOf("${dev.id}_signature_only") + overlapping.map { "${dev.id}_and_${it.id}_both_match" }
            for (name in names) {
                val skipped = assertIs<HeartbeatDecodeResult.Skipped>(HeartbeatDecoder.decode(payload(name)), name)
                assertTrue(skipped.reason.contains(dev.id), skipped.reason)
            }
        }
    }

    @Test
    fun candidatesWithDifferentOffsetsAreSkipped() {
        val base = layout("v3_s573")
        val shifted = HeartbeatLayout(
            id = "shifted",
            recordVersion = base.recordVersion,
            totalSize = base.totalSize,
            packed = base.packed,
            fields = base.fields.copy(chargeTimeOffset = base.fields.dischargeTimeOffset),
            scaleFields = base.scaleFields,
            paddingRanges = base.paddingRanges,
        )
        val result = HeartbeatDecoder.decodeWith(
            payload("layout_v3_s573"), listOf(base, shifted), emptyList(), emptyMap(),
        )
        assertTrue(assertIs<HeartbeatDecodeResult.Skipped>(result).reason.contains("ambiguous"))
    }

    @Test
    fun candidatesWithIdenticalOffsetsDecodeWithTheFirst() {
        val base = layout("v3_s573")
        val twin = HeartbeatLayout(
            "twin", base.recordVersion, base.totalSize, base.packed, base.fields, base.scaleFields, base.paddingRanges,
        )
        val result = HeartbeatDecoder.decodeWith(
            payload("layout_v3_s573"), listOf(base, twin), emptyList(), emptyMap(),
        )
        assertEquals("v3_s573", assertIs<HeartbeatDecodeResult.Decoded>(result).sample.layoutId)
    }

    @Test
    fun internalErrorBecomesSkipped() {
        val base = layout("v3_s573")
        val outOfBounds = listOf(
            intArrayOf(base.totalSize, 1000) to base.paddingRanges,
            base.scaleFields to intArrayOf(base.totalSize, 1),
        )
        for ((scaleFields, paddingRanges) in outOfBounds) {
            val broken = HeartbeatLayout(
                "broken", base.recordVersion, base.totalSize, base.packed, base.fields, scaleFields, paddingRanges,
            )
            val result = HeartbeatDecoder.decodeWith(payload("layout_v3_s573"), listOf(broken), emptyList(), emptyMap())
            val reason = assertIs<HeartbeatDecodeResult.Skipped>(result).reason
            assertTrue(reason.startsWith("decode error"), reason)
        }
    }

    @Test
    fun arbitraryInputNeverHitsAnInternalError() {
        val random = Random(87)
        val inputs = mutableListOf<ByteArray>()
        for (fixture in heartbeatFixtures) {
            val bytes = fixture.payloadHex.hexToBytes()
            repeat(20) {
                val mutated = bytes.copyOf()
                if (mutated.isNotEmpty()) mutated[random.nextInt(mutated.size)] = random.nextInt(256).toByte()
                inputs += mutated
            }
        }
        val sizes = HeartbeatLayouts.tagged.map { it.totalSize } + HeartbeatLayouts.devOnly.map { it.totalSize }
        for (size in sizes) {
            repeat(5) { inputs += random.nextBytes(size).also { it[0] = (it[0].toInt() and 0x03).toByte() } }
        }
        repeat(200) { inputs += random.nextBytes(random.nextInt(0, 700)) }
        for (input in inputs) {
            val result = HeartbeatDecoder.decode(input)
            if (result is HeartbeatDecodeResult.Skipped) {
                assertFalse(result.reason.startsWith("decode error"), result.reason)
            }
        }
    }
}

private fun String.hexToBytes(): ByteArray = ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
