package coredevices.pebble.battery

sealed interface HeartbeatDecodeResult {
    data class Decoded(val sample: BatterySample) : HeartbeatDecodeResult
    data class Skipped(val reason: String) : HeartbeatDecodeResult
}

/**
 * Decodes one native heartbeat record (DLS tag 87 item). A record is only decoded when exactly one
 * set of field offsets is consistent with its size, version, scale constants, padding and fw_version.
 */
object HeartbeatDecoder {
    private val fwVersionPattern = Regex("^v[0-9]+(\\.[0-9]+){1,3}(-.*)?$")

    fun decode(payload: ByteArray): HeartbeatDecodeResult =
        decodeWith(payload, HeartbeatLayouts.tagged, HeartbeatLayouts.devOnly, HeartbeatLayouts.tagToLayout)

    internal fun decodeWith(
        payload: ByteArray,
        tagged: List<HeartbeatLayout>,
        devOnly: List<DevLayoutSignature>,
        tagToLayout: Map<String, String>,
    ): HeartbeatDecodeResult = try {
        decodeOrSkip(payload, tagged, devOnly, tagToLayout)
    } catch (e: Exception) {
        HeartbeatDecodeResult.Skipped("decode error: $e")
    }

    private fun decodeOrSkip(
        payload: ByteArray,
        tagged: List<HeartbeatLayout>,
        devOnly: List<DevLayoutSignature>,
        tagToLayout: Map<String, String>,
    ): HeartbeatDecodeResult {
        if (payload.isEmpty()) return skipped("empty payload")
        val size = payload.size
        val version = payload[0].toInt() and 0xFF
        if (tagged.none { it.totalSize == size } && devOnly.none { it.totalSize == size }) {
            return skipped("unknown size $size")
        }
        val devMatches = devOnly.filter {
            it.totalSize == size && it.recordVersion == version && scalesMatch(payload, it.scaleFields)
        }
        if (devMatches.isNotEmpty()) {
            return skipped("matches dev-only layout ${devMatches.joinToString { it.id }}")
        }
        val candidates = tagged.filter { it.totalSize == size && it.recordVersion == version }
        if (candidates.isEmpty()) return skipped("no layout for version $version, size $size")

        val rejections = mutableListOf<String>()
        val validated = candidates.filter { layout ->
            val rejection = rejection(payload, layout, tagToLayout)
            if (rejection != null) rejections += "${layout.id}: $rejection"
            rejection == null
        }
        val layout = validated.firstOrNull() ?: return skipped(rejections.joinToString("; "))
        if (validated.any { it.fields != layout.fields }) {
            return skipped("ambiguous layouts ${validated.joinToString { it.id }}")
        }
        val timestamp = readInt64(payload, layout.fields.timestampOffset)
        if (timestamp < 0) return skipped("timestamp out of range")
        return HeartbeatDecodeResult.Decoded(sample(payload, layout, timestamp))
    }

    private fun rejection(payload: ByteArray, layout: HeartbeatLayout, tagToLayout: Map<String, String>): String? {
        if (!scalesMatch(payload, layout.scaleFields)) return "scale mismatch"
        if (!isZero(payload, layout.paddingRanges)) return "non-zero padding"
        val offset = layout.fields.fwVersionOffset ?: return null
        val length = layout.fields.fwVersionLength ?: return null
        val fwVersion = readCString(payload, offset, length) ?: return "fw_version not terminated"
        if (!fwVersionPattern.matches(fwVersion)) return "invalid fw_version"
        val tagLayout = tagToLayout[fwVersion]
        if (tagLayout != null && tagLayout != layout.id) return "fw tag $fwVersion belongs to $tagLayout"
        return null
    }

    private fun sample(payload: ByteArray, layout: HeartbeatLayout, timestamp: Long): BatterySample {
        val fields = layout.fields
        val socRaw = fields.soc?.let { readUInt32(payload, it.valueOffset) } ?: 0L
        val voltageRaw = fields.voltage?.let { readUInt32(payload, it.valueOffset) } ?: 0L
        val hasBatteryData = socRaw != 0L || voltageRaw != 0L
        return BatterySample(
            timestampSec = timestamp,
            utcOffsetSec = fields.utcOffsetOffset?.let { readInt32(payload, it) },
            fwVersion = fields.fwVersionOffset?.let { offset ->
                fields.fwVersionLength?.let { readCString(payload, offset, it) }
            },
            layoutId = layout.id,
            socPct = if (hasBatteryData) unsignedValue(payload, fields.soc) else null,
            socDropPct = if (hasBatteryData && fields.socDropReliable) unsignedValue(payload, fields.socDrop) else null,
            socMinPct = unsignedValue(payload, fields.socMin)?.takeIf { it != 0.0 },
            voltageV = if (hasBatteryData) unsignedValue(payload, fields.voltage) else null,
            voltageDeltaV = if (hasBatteryData) signedValue(payload, fields.voltageDelta) else null,
            timeToEmptySec = fields.timeToEmptyOffset?.let { readUInt32(payload, it) }?.takeIf { it != 0L },
            chargeTimeMs = fields.chargeTimeOffset?.let { readUInt32(payload, it) },
            dischargeTimeMs = fields.dischargeTimeOffset?.let { readUInt32(payload, it) },
            temperatureC = signedValue(payload, fields.temperature)?.takeIf { it != 0.0 },
        )
    }

    private fun skipped(reason: String) = HeartbeatDecodeResult.Skipped(reason)

    private fun scalesMatch(payload: ByteArray, scaleFields: IntArray): Boolean {
        for (i in scaleFields.indices step 2) {
            if (readUInt16(payload, scaleFields[i]) != scaleFields[i + 1]) return false
        }
        return true
    }

    private fun isZero(payload: ByteArray, ranges: IntArray): Boolean {
        for (i in ranges.indices step 2) {
            for (offset in ranges[i] until ranges[i] + ranges[i + 1]) {
                if (payload[offset] != 0.toByte()) return false
            }
        }
        return true
    }

    private fun readCString(payload: ByteArray, offset: Int, length: Int): String? {
        for (i in offset until offset + length) {
            if (payload[i] == 0.toByte()) return payload.decodeToString(offset, i)
        }
        return null
    }

    private fun unsignedValue(payload: ByteArray, field: ScaledField?): Double? =
        field?.let { readUInt32(payload, it.valueOffset).toDouble() / it.scale }

    private fun signedValue(payload: ByteArray, field: ScaledField?): Double? =
        field?.let { readInt32(payload, it.valueOffset).toDouble() / it.scale }

    private fun readUInt16(payload: ByteArray, offset: Int): Int =
        (payload[offset].toInt() and 0xFF) or ((payload[offset + 1].toInt() and 0xFF) shl 8)

    private fun readInt32(payload: ByteArray, offset: Int): Int =
        readUInt16(payload, offset) or (readUInt16(payload, offset + 2) shl 16)

    private fun readUInt32(payload: ByteArray, offset: Int): Long = readInt32(payload, offset).toLong() and 0xFFFFFFFFL

    private fun readInt64(payload: ByteArray, offset: Int): Long =
        readUInt32(payload, offset) or (readUInt32(payload, offset + 4) shl 32)
}
