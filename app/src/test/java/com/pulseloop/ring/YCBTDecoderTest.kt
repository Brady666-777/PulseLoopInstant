package com.pulseloop.ring

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime
import java.util.TimeZone

class YCBTDecoderTest {
    private val decoder = YCBTDecoder()

    @Test
    fun `live heart rate decodes`() {
        val frame = YCBTFrame.validating(hexToBytes("06010700521a55"))!!
        val events = decoder.decode(frame)
        val hr = events.first() as RingDecodedEvent.HeartRateSample
        assertEquals(82, hr.bpm)
    }

    @Test
    fun `live status decodes steps distance calories`() {
        val frame = YCBTFrame.validating(hexToBytes("06000c007b0297011a00b60d"))!!
        val events = decoder.decode(frame)
        val activity = events.first() as RingDecodedEvent.ActivityUpdate
        assertEquals(635, activity.steps)
        assertEquals(407, activity.distanceMeters)
        assertEquals(26, activity.calories)
    }

    @Test
    fun `live vitals decodes BP shape`() {
        val frame = YCBTFrame.validating(hexToBytes("060314006f4a44000000000000000000000074f1"))!!
        val events = decoder.decode(frame)
        val bp = events[0] as RingDecodedEvent.BloodPressureSample
        assertEquals(111, bp.systolic)
        assertEquals(74, bp.diastolic)
        val hr = events.first { it is RingDecodedEvent.HeartRateSample } as RingDecodedEvent.HeartRateSample
        assertEquals(68, hr.bpm)
    }

    @Test
    fun `live vitals decodes HRV shape`() {
        val frame = YCBTFrame.validating(hexToBytes("06031400000000b1000000000000000000001579"))!!
        val events = decoder.decode(frame)
        val hrv = events.first() as RingDecodedEvent.HrvSample
        assertEquals(177, hrv.value)
        assertEquals(1, events.size)
    }

    @Test
    fun `live vitals decodes SpO2 and temperature tail`() {
        val frame = YCBTFrame.validating(YCBTFrame.frame(byteArrayOf(0x06, 0x03, 118, 79, 70, 42, 97, 36, 4)))!!
        val events = decoder.decode(frame)
        val spo2 = events.first { it is RingDecodedEvent.Spo2Result } as RingDecodedEvent.Spo2Result
        assertEquals(97, spo2.value)
        val temp = events.first { it is RingDecodedEvent.TemperatureSample } as RingDecodedEvent.TemperatureSample
        assertEquals(36.4, temp.celsius, 0.001)
    }

    @Test
    fun `battery push decodes`() {
        val frame = YCBTFrame.validating(YCBTFrame.frame(byteArrayOf(0x06, 0x15, 0x01, 0x5b)))!!
        val events = decoder.decode(frame)
        val battery = events.first() as RingDecodedEvent.Battery
        assertEquals(91, battery.percent)
    }

    @Test
    fun `wearing status push decodes worn and not worn`() {
        val seconds = YCBTBytes.ringSeconds(Instant.now())
        val ts = byteArrayOf(
            (seconds and 0xFF).toByte(),
            ((seconds shr 8) and 0xFF).toByte(),
            ((seconds shr 16) and 0xFF).toByte(),
            ((seconds shr 24) and 0xFF).toByte(),
        )
        val worn = YCBTFrame.validating(YCBTFrame.frame(byteArrayOf(0x06, 0x13) + ts + byteArrayOf(0x01)))!!
        val ws = decoder.decode(worn).first() as RingDecodedEvent.WearingStatus
        assertTrue(ws.worn)

        val removed = YCBTFrame.validating(YCBTFrame.frame(byteArrayOf(0x06, 0x13) + ts + byteArrayOf(0x00)))!!
        val ws2 = decoder.decode(removed).first() as RingDecodedEvent.WearingStatus
        assertFalse(ws2.worn)
    }

    @Test
    fun `measurement status push decodes per type`() {
        fun decodeStatus(payload: ByteArray): RingDecodedEvent? {
            val frame = YCBTFrame.validating(YCBTFrame.frame(byteArrayOf(0x04, 0x13) + payload))!!
            return decoder.decode(frame).firstOrNull()
        }

        val hr = decodeStatus(byteArrayOf(0x00, 0x01, 72)) as RingDecodedEvent.HeartRateSample
        assertEquals(72, hr.bpm)

        val bp = decodeStatus(byteArrayOf(0x01, 0x01, 118, 79)) as RingDecodedEvent.BloodPressureSample
        assertEquals(118, bp.systolic)
        assertEquals(79, bp.diastolic)

        val spo2 = decodeStatus(byteArrayOf(0x02, 0x01, 98)) as RingDecodedEvent.Spo2Result
        assertEquals(98, spo2.value)

        val temp = decodeStatus(byteArrayOf(0x04, 0x01, 36, 5)) as RingDecodedEvent.TemperatureSample
        assertEquals(36.5, temp.celsius, 0.001)

        val sugar = decodeStatus(byteArrayOf(0x05, 0x01, 5, 5)) as RingDecodedEvent.BloodSugarSample
        assertEquals(5.5 * YCBTHealthRecords.MGDL_PER_MMOL, sugar.mgdl, 0.001)
    }

    @Test
    fun `measurement status push with no value acks`() {
        fun decodeStatus(payload: ByteArray): RingDecodedEvent? {
            val frame = YCBTFrame.validating(YCBTFrame.frame(byteArrayOf(0x04, 0x13) + payload))!!
            return decoder.decode(frame).firstOrNull()
        }
        assertTrue(decodeStatus(byteArrayOf(0x00, 0x00, 0x00)) is RingDecodedEvent.CommandAck)
        assertTrue(decodeStatus(byteArrayOf(0x03, 0x01, 16)) is RingDecodedEvent.CommandAck)
    }

    /**
     * `04 0e [mode, status]` — the ring ending a spot measurement itself (issue #59). Layout from
     * the vendor app: `BaseMeasureActivity.onDataResponse` matches `bArr[0]` against the screen's
     * own measurement type and switches on `bArr[1]` (1 success, 2 failed, else cancelled).
     */
    @Test
    fun `measurement result push reports which measurement ended and how`() {
        fun result(payload: ByteArray): RingDecodedEvent {
            val frame = YCBTFrame.validating(YCBTFrame.frame(byteArrayOf(0x04, 0x0e) + payload))!!
            return decoder.decode(frame).single()
        }

        // The reporter's capture: heart rate (mode 0x00), success.
        val ok = result(byteArrayOf(0x00, 0x01)) as RingDecodedEvent.MeasurementComplete
        assertEquals(YCBTMeasurementMode.HEART_RATE, ok.mode)
        assertTrue(ok.success)

        val failed = result(byteArrayOf(0x02, 0x02)) as RingDecodedEvent.MeasurementComplete
        assertEquals(YCBTMeasurementMode.SPO2, failed.mode)
        assertFalse("2 is the vendor's `measure failed`", failed.success)

        val cancelled = result(byteArrayOf(0x00, 0x03)) as RingDecodedEvent.MeasurementComplete
        assertFalse("anything but 1 is a failure", cancelled.success)
    }

    /** The vendor ignores a payload it cannot match against a type + status pair; so do we. */
    @Test
    fun `a measurement result too short to name a mode stays an ack`() {
        val frame = YCBTFrame.validating(YCBTFrame.frame(byteArrayOf(0x04, 0x0e, 0x01)))!!
        assertTrue(decoder.decode(frame).single() is RingDecodedEvent.CommandAck)
    }

    @Test
    fun `HRV status tail remains undecoded without a captured layout`() {
        val frame = YCBTFrame.validating(YCBTFrame.frame(byteArrayOf(0x04, 0x13, 0x0a, 0x01, 0x2a)))!!
        val events = decoder.decode(frame)

        assertTrue(events.single() is RingDecodedEvent.CommandAck)
        assertFalse(events.any { it is RingDecodedEvent.HrvSample })
    }


    @Test
    fun `measurement start reply distinguishes acceptance from refusal`() {
        fun reply(status: Int, startedMode: Int?): RingDecodedEvent {
            val frame = YCBTFrame.validating(YCBTFrame.frame(byteArrayOf(0x03, 0x2f, status.toByte())))!!
            return decoder.decode(frame, startedMode = startedMode).first()
        }
        val rejected = reply(0x01, YCBTMeasurementMode.HRV) as RingDecodedEvent.MeasurementRejected
        assertEquals(YCBTMeasurementMode.HRV, rejected.mode)

        assertTrue(reply(0x00, YCBTMeasurementMode.HRV) is RingDecodedEvent.CommandAck)
        assertTrue(reply(0x01, null) is RingDecodedEvent.CommandAck)
    }

    @Test
    fun `device info decodes battery and firmware`() {
        val frame = YCBTFrame.validating(hexToBytes("02001e00a30012010064000100030000000001000000010000000000ef10"))!!
        val events = decoder.decode(frame)
        val battery = events.first { it is RingDecodedEvent.Battery } as RingDecodedEvent.Battery
        assertEquals(100, battery.percent)
        val status = events.first { it is RingDecodedEvent.Status } as RingDecodedEvent.Status
        assertEquals("1.18", status.firmware)
    }

    @Test
    fun `firmware sub version is zero padded`() {
        val frame = YCBTFrame.validating(YCBTFrame.frame(byteArrayOf(0x02, 0x00, 0xa3.toByte(), 0x00, 0x05, 0x01, 0x00, 0x64)))!!
        val events = decoder.decode(frame)
        val status = events.first { it is RingDecodedEvent.Status } as RingDecodedEvent.Status
        assertEquals("1.05", status.firmware)
    }

    @Test
    fun `date decode uses the record instant DST offset`() {
        val tz = TimeZone.getTimeZone("America/New_York")
        val winter = LocalDateTime.of(2026, 1, 15, 12, 0).atZone(tz.toZoneId()).toInstant()
        val summer = LocalDateTime.of(2026, 7, 15, 12, 0).atZone(tz.toZoneId()).toInstant()

        assertEquals(winter, YCBTBytes.date(YCBTBytes.ringSeconds(winter, tz), tz))
        assertEquals(summer, YCBTBytes.date(YCBTBytes.ringSeconds(summer, tz), tz))
        assertEquals(3_600L, winter.epochSecond - summer.epochSecond + 181 * 86_400L)
    }

    @Test
    fun `date round trips across spring DST boundary`() {
        val tz = TimeZone.getTimeZone("America/New_York")
        val before = Instant.parse("2026-03-08T06:30:00Z")
        val after = Instant.parse("2026-03-08T07:30:00Z")

        assertEquals(before, YCBTBytes.date(YCBTBytes.ringSeconds(before, tz), tz))
        assertEquals(after, YCBTBytes.date(YCBTBytes.ringSeconds(after, tz), tz))
    }

    @Test
    fun `fall DST overlap deterministically chooses the earlier offset`() {
        val tz = TimeZone.getTimeZone("America/New_York")
        val firstOccurrence = Instant.parse("2026-11-01T05:30:00Z")
        val secondOccurrence = Instant.parse("2026-11-01T06:30:00Z")
        val encoded = YCBTBytes.ringSeconds(firstOccurrence, tz)

        // The ring cannot represent which 01:30 occurrence it meant: both encode identically.
        assertEquals(encoded, YCBTBytes.ringSeconds(secondOccurrence, tz))
        assertEquals(firstOccurrence, YCBTBytes.date(encoded, tz))
    }

    @Test
    fun `u24 reads three bytes little endian`() {
        assertEquals(72000, YCBTBytes.u24(byteArrayOf(0x40, 0x19, 0x01), 0))
        assertEquals(0, YCBTBytes.u24(byteArrayOf(0x00, 0x00), 0))
    }

    @Test
    fun `appControlWave ack and 06 0f MulPPG waveform frame decode`() {
        val ackFrame = YCBTFrame.validating(hexToBytes("030b0700005164"))!!
        val ackEvents = decoder.decode(ackFrame)
        val ack = ackEvents.single() as RingDecodedEvent.CommandAck
        assertEquals(0x0bu.toUByte(), ack.commandId)

        val ppgFrame = YCBTFrame.validating(
            hexToBytes(
                "060fb0000526709a000064900000929a000065900000b69a000064900000d19a000068900000" +
                    "f09a00006b900000ca9a000065900000329a000050900000d199000046900000bc9900004690" +
                    "0000b299000047900000a099000048900000a799000049900000a29900004590000084990000" +
                    "449000007b990000429000008a990000479000009b9900004a900000b59900004a900000c899" +
                    "00004c900000d39900004f900000dd9900004c9000001572"
            )
        )!!
        val ppg = decoder.decode(ppgFrame).single() as RingDecodedEvent.MulPpgWaveform
        assertEquals(0x05, ppg.sampleType)
        assertEquals(0x26, ppg.seq)
        assertEquals(21, ppg.green.size)
        assertEquals(21, ppg.ir.size)
        assertTrue(ppg.red.isEmpty())
        assertEquals(39536, ppg.green.first())
        assertEquals(36964, ppg.ir.first())
        assertEquals(39389, ppg.green.last())
        assertEquals(36940, ppg.ir.last())
    }

    @Test
    fun `03 14 AppECGPPGStatus decodes not-worn and sensor-fault states`() {
        // Real captured Smart Ring 9676 (FW 1.18) frame when 03 0b started off-finger:
        // EcgStatus=0x00, PPGStatus=0x01 (not worn).
        val notWornFrame = YCBTFrame.validating(
            hexToBytes("0314140000012100000000002c00000014006262")
        )!!
        val status = decoder.decode(notWornFrame).single() as RingDecodedEvent.PpgWearStatus
        assertEquals(0x00, status.ecgStatus)
        assertEquals(0x01, status.ppgStatus)
        assertFalse(status.isWorn)
        assertFalse(status.isSensorFault)
        assertEquals("ppg_wear_status", status.kind)

        // Synthetic worn (0x00) and sensor-fault (0x02) frames
        val wornFrame = YCBTFrame(type = YCBTGroup.APP_CONTROL, cmd = YCBTCommand.ECG_PPG_STATUS, payload = byteArrayOf(0x00, 0x00))
        val worn = decoder.decode(wornFrame).single() as RingDecodedEvent.PpgWearStatus
        assertTrue(worn.isWorn)
        assertFalse(worn.isSensorFault)

        val faultFrame = YCBTFrame(type = YCBTGroup.APP_CONTROL, cmd = YCBTCommand.ECG_PPG_STATUS, payload = byteArrayOf(0x00, 0x02))
        val fault = decoder.decode(faultFrame).single() as RingDecodedEvent.PpgWearStatus
        assertFalse(fault.isWorn)
        assertTrue(fault.isSensorFault)
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "")
        require(clean.length % 2 == 0)
        return clean.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
