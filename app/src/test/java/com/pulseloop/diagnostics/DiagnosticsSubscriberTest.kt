package com.pulseloop.diagnostics

import com.pulseloop.ring.PacketDirection
import com.pulseloop.ring.PulseEvent
import com.pulseloop.ring.RingDecodedEvent
import com.pulseloop.ring.RingDeviceType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class DiagnosticsSubscriberTest {

    @Test
    fun `mul_ppg_waveform packets are excluded from raw_packets persistence`() {
        val ppgPacket = PulseEvent.RawPacket(
            direction = PacketDirection.INCOMING,
            data = byteArrayOf(0x06, 0x0f, 0x0a, 0x00, 0x05, 0x00),
            decoded = RingDecodedEvent.MulPpgWaveform(
                sampleType = 0x05,
                seq = 0,
                green = listOf(38000),
                ir = listOf(36000),
                _timestamp = Instant.EPOCH,
            ),
            deviceType = RingDeviceType.YCBT,
        )
        assertFalse(DiagnosticsSubscriber.shouldPersistRawPacket(ppgPacket))
    }

    @Test
    fun `normal control and vital packets still persist to raw_packets`() {
        val ackPacket = PulseEvent.RawPacket(
            direction = PacketDirection.OUTGOING,
            data = byteArrayOf(0x03, 0x0b, 0x08, 0x00, 0x02, 0x04),
            decoded = RingDecodedEvent.CommandAck(0x03u),
            deviceType = RingDeviceType.YCBT,
        )
        val hrPacket = PulseEvent.RawPacket(
            direction = PacketDirection.INCOMING,
            data = byteArrayOf(0x04, 0x13, 0x08, 0x00, 0x00, 0x48),
            decoded = RingDecodedEvent.HeartRateSample(bpm = 72, _timestamp = Instant.EPOCH),
            deviceType = RingDeviceType.YCBT,
        )
        assertTrue(DiagnosticsSubscriber.shouldPersistRawPacket(ackPacket))
        assertTrue(DiagnosticsSubscriber.shouldPersistRawPacket(hrPacket))
    }
}
