package io.rebble.libpebblecommon.packets

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs

@OptIn(ExperimentalUnsignedTypes::class)
class AppMessageTupleTest {
    @Test fun typedDataDecodesToTheTypesTheAutomationBridgeEncodes() {
        assertEquals(UInt.MAX_VALUE.toULong(), assertIs<ULong>(AppMessageTuple.createUInt(0u, UInt.MAX_VALUE).getTypedData()))
        assertEquals(-123L, assertIs<Long>(AppMessageTuple.createInt(1u, -123).getTypedData()))
        assertEquals("123", assertIs<String>(AppMessageTuple.createString(2u, "123").getTypedData()))
        assertContentEquals(ubyteArrayOf(0u, 255u), assertIs<UByteArray>(AppMessageTuple.createUByteArray(3u, ubyteArrayOf(0u, 255u)).getTypedData()))
    }
}
