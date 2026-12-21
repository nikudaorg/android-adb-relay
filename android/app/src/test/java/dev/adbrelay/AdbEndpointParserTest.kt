package dev.adbrelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdbEndpointParserTest {
    @Test fun readsConnectionAndPairingAddressesFromSettings() {
        assertEquals(37761, AdbEndpointParser.port("192.168.1.5:37761"))
        assertEquals(42403, AdbEndpointParser.port("IP address & Port\n192.168.1.5:42403"))
        assertEquals(65535, AdbEndpointParser.port("10.0.2.16:65535"))
    }
    @Test fun ignoresCodesLabelsAndInvalidPortRanges() {
        assertNull(AdbEndpointParser.port("123456"))
        assertNull(AdbEndpointParser.port("Pair device with pairing code"))
        assertNull(AdbEndpointParser.port("192.168.1.5:65536"))
        assertNull(AdbEndpointParser.port("192.168.1.5:80"))
    }
}
