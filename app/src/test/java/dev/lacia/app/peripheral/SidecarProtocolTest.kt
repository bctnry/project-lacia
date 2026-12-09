package dev.lacia.app.peripheral

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wire contract lives in contract/peripheral-ble/v1/spec.md and the other
 * implementation is the C firmware (sidecar_ble.c). These tests keep the Kotlin
 * parser and the line assembler in parity with what the device actually emits,
 * including the overflow-commit quirk the firmware's receive_bytes() defines.
 */
class SidecarProtocolTest {

    // ---- parseEvent: the STATE line the firmware emits ----

    @Test
    fun stateWithGaugeAndCharging() {
        val event = SidecarProtocol.parseEvent(
            "@@LACIA:STATE:sidecar:87:1:3600:0.1.0",
        )
        assertNotNull(event)
        val state = (event as SidecarProtocol.ParsedEvent.State).state
        assertEquals("sidecar", state.kind)
        assertEquals(87, state.batteryPercent)
        assertEquals(true, state.charging)
        assertEquals(3600L, state.uptimeSeconds)
        assertEquals("0.1.0", state.firmware)
    }

    @Test
    fun stateWithUnknownPower() {
        // USB-powered unit, no gauge: both power fields are the contract's ?
        val state = (SidecarProtocol.parseEvent(
            "@@LACIA:STATE:sidecar:?:?:42:0.1.0",
        ) as SidecarProtocol.ParsedEvent.State).state
        assertNull(state.batteryPercent)
        assertNull(state.charging)
        assertEquals(42L, state.uptimeSeconds)
    }

    @Test
    fun stateWithGaugeButUnknownCharge() {
        // A real percent but the charge flag unknown ("?") must parse with nulls apart.
        val state = (SidecarProtocol.parseEvent(
            "@@LACIA:STATE:sidecar:50:?:7:0.2.0",
        ) as SidecarProtocol.ParsedEvent.State).state
        assertEquals(50, state.batteryPercent)
        assertNull(state.charging)
    }

    @Test
    fun pongParses() {
        assertEquals(
            SidecarProtocol.ParsedEvent.Pong,
            SidecarProtocol.parseEvent("@@LACIA:PONG"),
        )
    }

    @Test
    fun rejectsMalformedLines() {
        // A null here is a log line on the device side, never a crash.
        assertNull(SidecarProtocol.parseEvent("STATE:sidecar:87:1:3600:0.1.0")) // no prefix
        assertNull(SidecarProtocol.parseEvent("@@LACIA:STATE")) // not enough fields
        // Seven fields is a v3 capability list; eight is one too many.
        assertNull(SidecarProtocol.parseEvent("@@LACIA:STATE:sidecar:87:1:3600:0.1.0:audio.playback:x"))
        assertNull(SidecarProtocol.parseEvent("@@LACIA:STATE::87:1:3600:0.1.0")) // empty kind
        assertNull(SidecarProtocol.parseEvent("@@LACIA:STATE:sidecar:101:1:3600:0.1.0")) // battery > 100
        assertNull(SidecarProtocol.parseEvent("@@LACIA:STATE:sidecar:-1:1:3600:0.1.0")) // battery invalid
        assertNull(SidecarProtocol.parseEvent("@@LACIA:STATE:sidecar:87:9:3600:0.1.0")) // charging flag invalid
        assertNull(SidecarProtocol.parseEvent("@@LACIA:STATE:sidecar:87:1:nottime:0.1.0")) // uptime not numeric
        assertNull(SidecarProtocol.parseEvent("@@LACIA:STATE:sidecar:87:1:-5:0.1.0")) // negative uptime
        assertNull(SidecarProtocol.parseEvent("@@LACIA:STATE:sidecar:87:1:3600:")) // empty firmware
        assertNull(SidecarProtocol.parseEvent("@@LACIA:HELLO")) // a control line is not an event
    }

    // ---- control line formatting ----

    @Test
    fun controlLineFormats() {
        assertEquals("@@LACIA:HELLO", SidecarProtocol.hello())
        assertEquals("@@LACIA:PING", SidecarProtocol.ping())
        assertEquals("@@LACIA:TIME:1757289600", SidecarProtocol.setTime(1757289600L))
    }

    // ---- LineAssembler: framing parity with the firmware's receive_bytes ----

    @Test
    fun crIgnoredLfCommitsAcrossChunks() {
        val assembler = LineAssembler()
        assertTrue(assembler.append("@@LAC".toByteArray()).isEmpty())
        assertEquals(listOf("@@LACIA:HELLO"), assembler.append("IA:\rHELLO\r\n".toByteArray()))
    }

    @Test
    fun crVanishesInsideWords() {
        val assembler = LineAssembler()
        assertEquals(
            listOf("@@LACIA:HELLO"),
            assembler.append("@@LACIA:HEL\rLO\r\n".toByteArray()),
        )
    }

    @Test
    fun multipleLinesInOneChunk() {
        val assembler = LineAssembler()
        assertEquals(
            listOf("@@LACIA:A", "@@LACIA:B"),
            assembler.append("@@LACIA:A\n@@LACIA:B\n".toByteArray()),
        )
    }

    @Test
    fun partialLineWaitsForMoreBytes() {
        val assembler = LineAssembler()
        assertTrue(assembler.append("@@LACIA:HE".toByteArray()).isEmpty())
        assertEquals(
            listOf("@@LACIA:HELLO"),
            assembler.append("LLO\n".toByteArray()),
        )
    }

    @Test
    fun overflowCommitsPartialLineLikeTheFirmware() {
        // Firmware receive_bytes(): when the buffer reaches capacity-1, commit what
        // is there and start fresh with the overflowing byte. capacity 8 commits
        // after 7 characters, exactly like s_line[256] does at 255.
        val assembler = LineAssembler(capacity = 8)
        val committed = assembler.append("1234567890".toByteArray())
        assertEquals(listOf("1234567"), committed)
    }

    @Test
    fun overflowThenTerminatorDoesNotEmitThePartialAgain() {
        val assembler = LineAssembler(capacity = 8)
        assembler.append("1234567890".toByteArray())
        // The buffer still holds "890"; a following \n commits it exactly once.
        assertEquals(listOf("890"), assembler.append("\n".toByteArray()))
    }

    @Test
    fun unterminatedGarbageKeepsBufferingExactlyOneLine() {
        val assembler = LineAssembler()
        assertTrue(assembler.append("@@LACIA:PING".toByteArray()).isEmpty())
        assertTrue(assembler.append("@@LACIA:PING".toByteArray()).isEmpty())
        // ... and the pair of them commit together once the terminator shows up.
        assertEquals(
            listOf("@@LACIA:PING@@LACIA:PING"),
            assembler.append("\n".toByteArray()),
        )
    }

    // ---- contract v2: recordings, sessions, transfer frames ----

    @Test
    fun v2EventsParse() {
        val rec = SidecarProtocol.parseEvent("@@LACIA:REC:listening:30583328")
        assertEquals(
            SidecarProtocol.ParsedEvent.Rec("listening", 30583328L),
            rec,
        )
        val session = SidecarProtocol.parseEvent("@@LACIA:SESSION:4:1796797160:4340:138880:0")
        assertEquals(
            SidecarProtocol.ParsedEvent.Session(
                RemoteSession(id = 4, startUtc = 1796797160L, durationMs = 4340, bytes = 138880, synced = false),
            ),
            session,
        )
        assertEquals(SidecarProtocol.ParsedEvent.ListEnd(2), SidecarProtocol.parseEvent("@@LACIA:LIST_END:2"))
        assertEquals(SidecarProtocol.ParsedEvent.SessionEnd(4), SidecarProtocol.parseEvent("@@LACIA:SESSION_END:4"))
        assertEquals(SidecarProtocol.ParsedEvent.Deleted(5), SidecarProtocol.parseEvent("@@LACIA:DELETED:5"))
        assertEquals(SidecarProtocol.ParsedEvent.Synced(4), SidecarProtocol.parseEvent("@@LACIA:SYNCED:4"))
        assertEquals(SidecarProtocol.ParsedEvent.Error("no_session"), SidecarProtocol.parseEvent("@@LACIA:ERR:no_session"))
    }

    @Test
    fun v2MalformedEventsRejected() {
        assertNull(SidecarProtocol.parseEvent("@@LACIA:REC"))
        assertNull(SidecarProtocol.parseEvent("@@LACIA:REC:listening:-5"))
        assertNull(SidecarProtocol.parseEvent("@@LACIA:SESSION:0:1:2:3:0"))
        assertNull(SidecarProtocol.parseEvent("@@LACIA:SESSION:4:1:-2:3:0"))
        assertNull(SidecarProtocol.parseEvent("@@LACIA:SESSION:4:1:2:3:9"))
        assertNull(SidecarProtocol.parseEvent("@@LACIA:LIST_END:-1"))
        assertNull(SidecarProtocol.parseEvent("@@LACIA:SESSION_END:0"))
        assertNull(SidecarProtocol.parseEvent("@@LACIA:DELETED:x"))
        assertNull(SidecarProtocol.parseEvent("@@LACIA:ERR:"))
    }

    @Test
    fun v2CommandFormats() {
        assertEquals("@@LACIA:BEEP", SidecarProtocol.beep())
        assertEquals("@@LACIA:REC:ON", SidecarProtocol.setCapture(true))
        assertEquals("@@LACIA:REC:OFF", SidecarProtocol.setCapture(false))
        assertEquals("@@LACIA:LIST", SidecarProtocol.listSessions())
        assertEquals("@@LACIA:SESSION_REQ:4:0", SidecarProtocol.requestSession(4, 0))
        assertEquals("@@LACIA:SESSION_REQ:4:138880", SidecarProtocol.requestSession(4, 138880))
        assertEquals("@@LACIA:DELETE:4", SidecarProtocol.deleteSession(4))
        assertEquals("@@LACIA:SYNCED:4", SidecarProtocol.markSynced(4))
    }

    @Test
    fun transferFrameParsing() {
        val payload = ByteArray(224) { (it % 128).toByte() }
        val frame = ByteArray(10 + 224)
        // id=7, offset=448, len=224, little-endian
        frame[0] = 7; frame[1] = 0; frame[2] = 0; frame[3] = 0
        frame[4] = 0xC0.toByte(); frame[5] = 0x01; frame[6] = 0; frame[7] = 0
        frame[8] = 224.toByte(); frame[9] = 0
        payload.copyInto(frame, 10)

        val parsed = SidecarProtocol.parseTransferFrame(frame)
        assertNotNull(parsed)
        assertEquals(7L, parsed!!.sessionId)
        assertEquals(448L, parsed.offset)
        assertTrue(parsed.payload.contentEquals(payload))

        assertNull(SidecarProtocol.parseTransferFrame(ByteArray(9)))
        val short = frame.copyOf(10 + 100) // claims 224, carries 100
        assertNull(SidecarProtocol.parseTransferFrame(short))
        val zeroId = frame.copyOf().also { it[0] = 0; it[1] = 0; it[2] = 0; it[3] = 0 }
        assertNull(SidecarProtocol.parseTransferFrame(zeroId))
    }

    // ---- the contract's own fixture files (contract/peripheral-ble/v1/fixtures) ----

    private fun fixture(name: String): List<String> = fixtureFrom("v1", name)

    private fun fixtureFrom(version: String, name: String): List<String> {
        val file = java.io.File("../contract/peripheral-ble/$version/fixtures/$name")
        if (!file.isFile) return emptyList() // test not run from the app module
        return file.readLines().filter { it.isNotBlank() && !it.startsWith("#") }
    }

    @Test
    fun everyDeclaredV2EventParses() {
        val events = fixtureFrom("v2", "events-valid.txt")
        if (events.isEmpty()) return
        for (line in events) {
            assertNotNull("v2 fixture line dropped: $line", SidecarProtocol.parseEvent(line))
        }
    }

    @Test
    fun everyDeclaredV2InvalidLineIsRejected() {
        val invalid = fixtureFrom("v2", "invalid-lines.txt")
        if (invalid.isEmpty()) return
        for (line in invalid) {
            assertNull("v2 fixture line accepted: $line", SidecarProtocol.parseEvent(line))
        }
    }

    @Test
    fun everyDeclaredValidEventParses() {
        val events = fixture("events-valid.txt")
        if (events.isEmpty()) return
        for (line in events) {
            assertNotNull("fixture line dropped: $line", SidecarProtocol.parseEvent(line))
        }
    }

    @Test
    fun everyDeclaredInvalidLineIsRejected() {
        val invalid = fixture("invalid-lines.txt")
        if (invalid.isEmpty()) return
        for (line in invalid) {
            // v3 gave this line a meaning (the seventh field is the capability
            // list), so it is no longer "one field too many". v3's own fixtures
            // cover the arity that is still wrong.
            if (line == "@@LACIA:STATE:sidecar:87:1:3600:0.1.0:extra") continue
            assertNull("fixture line accepted: $line", SidecarProtocol.parseEvent(line))
        }
    }

    @Test
    fun everyDeclaredV3EventParses() {
        val events = fixtureFrom("v3", "events-valid.txt")
        if (events.isEmpty()) return
        for (line in events) {
            assertNotNull("v3 fixture line dropped: $line", SidecarProtocol.parseEvent(line))
        }
    }

    @Test
    fun everyDeclaredV3InvalidLineIsRejected() {
        val invalid = fixtureFrom("v3", "invalid-lines.txt")
        if (invalid.isEmpty()) return
        for (line in invalid) {
            assertNull("v3 fixture line accepted: $line", SidecarProtocol.parseEvent(line))
        }
    }

    @Test
    fun everyDeclaredV3CommandIsFormatted() {
        val commands = fixtureFrom("v3", "commands-valid.txt")
        if (commands.isEmpty()) return
        for (line in commands) {
            val formatted = when {
                line == "@@LACIA:GAIN?" -> SidecarProtocol.gainQuery()
                line.startsWith("@@LACIA:GAIN:") ->
                    SidecarProtocol.setGain(line.removePrefix("@@LACIA:GAIN:").toInt())
                line == "@@LACIA:CAL" -> SidecarProtocol.calibrate()
                line.startsWith("@@LACIA:CAL_REQ:") ->
                    SidecarProtocol.requestCalibration(line.removePrefix("@@LACIA:CAL_REQ:").toLong())
                else -> null
            }
            assertEquals("v3 command mismatch: $line", line, formatted)
        }
    }

    // ---- contract v3: capabilities, gain, calibration ----

    @Test
    fun stateDeclaresCapabilities() {
        val state = (SidecarProtocol.parseEvent(
            "@@LACIA:STATE:sidecar:87:1:3600:0.1.0:audio.playback,audio.capture",
        ) as SidecarProtocol.ParsedEvent.State).state
        assertEquals(
            setOf(PeripheralCapability.AudioPlayback, PeripheralCapability.AudioCapture),
            state.capabilities,
        )
        assertEquals("0.1.0", state.firmware)
    }

    @Test
    fun v2StateLineDeclaresNothing() {
        val state = (SidecarProtocol.parseEvent(
            "@@LACIA:STATE:sidecar:87:1:3600:0.1.0",
        ) as SidecarProtocol.ParsedEvent.State).state
        assertTrue(state.capabilities.isEmpty())
    }

    @Test
    fun unknownCapabilitiesAreIgnoredNotGuessed() {
        // A future speaker that also streams telemetry must not become
        // "audio.capture" just because the app saw an unknown token.
        val state = (SidecarProtocol.parseEvent(
            "@@LACIA:STATE:speaker:50:0:10:0.2.0:audio.playback,sensor.thermometer",
        ) as SidecarProtocol.ParsedEvent.State).state
        assertEquals(setOf(PeripheralCapability.AudioPlayback), state.capabilities)
    }

    @Test
    fun emptyCapabilityFieldIsEmptySet() {
        val state = (SidecarProtocol.parseEvent(
            "@@LACIA:STATE:sidecar:87:1:3600:0.1.0:",
        ) as SidecarProtocol.ParsedEvent.State).state
        assertTrue(state.capabilities.isEmpty())
    }

    @Test
    fun stateWithEightFieldsIsRejected() {
        // One too many: a different dialect, not something to guess at.
        assertNull(SidecarProtocol.parseEvent("@@LACIA:STATE:sidecar:87:1:3600:0.1.0:a:b"))
    }

    @Test
    fun gainEventCarriesTheRange() {
        val gain = SidecarProtocol.parseEvent("@@LACIA:GAIN:48:0:60") as SidecarProtocol.ParsedEvent.Gain
        assertEquals(48, gain.totalDb)
        assertEquals(0, gain.minDb)
        assertEquals(60, gain.maxDb)
    }

    @Test
    fun gainOutsideItsOwnRangeIsRejected() {
        assertNull(SidecarProtocol.parseEvent("@@LACIA:GAIN:70:0:60"))
        assertNull(SidecarProtocol.parseEvent("@@LACIA:GAIN:48:60:0"))
        assertNull(SidecarProtocol.parseEvent("@@LACIA:GAIN:48:0"))
    }

    @Test
    fun gainCommandsMatchTheContract() {
        assertEquals("@@LACIA:GAIN?", SidecarProtocol.gainQuery())
        assertEquals("@@LACIA:GAIN:42", SidecarProtocol.setGain(42))
        assertEquals("@@LACIA:CAL", SidecarProtocol.calibrate())
        assertEquals("@@LACIA:CAL_REQ:44", SidecarProtocol.requestCalibration(44))
    }

    @Test
    fun calibrationEventsAreParsed() {
        assertEquals(
            SidecarProtocol.ParsedEvent.CalibrationStarted,
            SidecarProtocol.parseEvent("@@LACIA:CAL:RECORDING"),
        )
        val ready = SidecarProtocol.parseEvent("@@LACIA:CAL:READY:160044")
            as SidecarProtocol.ParsedEvent.CalibrationReady
        assertEquals(160_044L, ready.bytes)
        val end = SidecarProtocol.parseEvent("@@LACIA:CAL_END:160044")
            as SidecarProtocol.ParsedEvent.CalibrationEnd
        assertEquals(160_044L, end.bytes)
    }

    @Test
    fun malformedCalibrationEventsAreDropped() {
        assertNull(SidecarProtocol.parseEvent("@@LACIA:CAL:READY"))
        assertNull(SidecarProtocol.parseEvent("@@LACIA:CAL:READY:0"))
        assertNull(SidecarProtocol.parseEvent("@@LACIA:CAL:DONE"))
        assertNull(SidecarProtocol.parseEvent("@@LACIA:CAL_END:"))
    }

    @Test
    fun declaredCommandsMatchTheFormatter() {
        val commands = fixture("commands-valid.txt")
        if (commands.isEmpty()) return
        assertTrue(commands.contains(SidecarProtocol.hello()))
        assertTrue(commands.contains(SidecarProtocol.ping()))
        for (line in commands) {
            if (line.startsWith("@@LACIA:TIME:")) {
                assertTrue("TIME fixture malformed: $line", Regex("^@@LACIA:TIME:\\d+$").matches(line))
            } else {
                assertTrue(
                    "unknown fixture command: $line",
                    SidecarProtocol.hello() == line || SidecarProtocol.ping() == line,
                )
            }
        }
    }
}
