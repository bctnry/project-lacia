package dev.lacia.app.peripheral

import android.os.ParcelUuid
import java.util.UUID

/**
 * The client-side mirror of `contract/peripheral-ble/v1/spec.md`. The firmware's
 * `sidecar_ble.c` holds the other copy of this knowledge; changing one without the
 * other is how two devices end up able to connect and talk gibberish to each other.
 */
object LaciaBleProfile {

    /** The only UUID scanning filters on; it lives in the device's adv packet. */
    val service: ParcelUuid =
        ParcelUuid.fromString("9E450001-EA8F-4821-B79A-D0D6FCAC2BB0")

    /** CONTROL characteristic: the app writes `@@LACIA:` lines here. */
    val controlCharacteristic: UUID =
        UUID.fromString("9E450002-EA8F-4821-B79A-D0D6FCAC2BB0")

    /** STATE characteristic: the device notifies `@@LACIA:` events here. */
    val stateCharacteristic: UUID =
        UUID.fromString("9E450003-EA8F-4821-B79A-D0D6FCAC2BB0")

    /** TRANSFER characteristic (contract v2): binary session chunks. */
    val transferCharacteristic: UUID =
        UUID.fromString("9E450004-EA8F-4821-B79A-D0D6FCAC2BB0")

    /** Battery Service, read as a fallback only; the STATE line is authoritative. */
    val batteryService: UUID =
        UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")

    /**
     * The CCCD that switches a characteristic's notifications on. The obvious
     * `BluetoothGattDescriptor.CLIENT_CHARACTERISTIC_CONFIG` constant is hidden
     * API, absent from the public SDK stubs (verified against android-35); every
     * working sample carries the raw UUID instead, so we do too.
     */
    val clientCharacteristicConfig: UUID =
        UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    val deviceNamePrefix: String = "Lacia "

    /** Both ends request this; every v1 line fits one MTU-247 ATT payload. */
    const val MTU: Int = 247

    /** No event for this long on an otherwise connected link means the link is half-dead. */
    const val EVENT_STALE_MS: Long = 90_000L

    /** Reconnect schedule after a drop of a deliberately connected device. */
    val RECONNECT_BACKOFF_MS: LongArray = longArrayOf(1_000L, 2_000L, 5_000L, 10_000L)
}

/**
 * Data class for one `@@LACIA:STATE:<kind>:<battery>:<charging>:<uptime>:<fw>` line.
 * `batteryPercent` and `charging` are null where the device reports `?` — null means
 * "the device does not know", which is honest USB-only behaviour, not an error.
 */
data class PeripheralState(
    val kind: String,
    val batteryPercent: Int?,
    val charging: Boolean?,
    val uptimeSeconds: Long,
    val firmware: String,
    /** What the device says it can be asked to do (contract v3). */
    val capabilities: Set<PeripheralCapability> = emptySet(),
    /** The tokens exactly as sent, including ones this app does not know yet. */
    val declaredCapabilities: List<String> = emptyList(),
)

/**
 * Contract v3 capabilities: a thing the device can be asked to do, not a piece
 * of hardware it contains. Unknown tokens are dropped, never guessed at, so a
 * newer device still works with this app.
 */
enum class PeripheralCapability(val wire: String) {
    /** Produces sound on command: the calibration volume check, prompts. */
    AudioPlayback("audio.playback"),

    /** Captures audio and hands it over, live or as a clip: calibration, memos. */
    AudioCapture("audio.capture");

    companion object {
        fun parse(token: String): PeripheralCapability? =
            entries.firstOrNull { it.wire == token.trim() }
    }
}

/**
 * Turns the byte stream of one connection into complete lines. Contract framing:
 * `\r` is ignored anywhere, `\n` commits, and an overflowing line commits what it
 * has and starts fresh — mirroring `receive_bytes()` in the firmware exactly so a
 * hostile sender splits identically on both ends. Committed bytes decode as UTF-8,
 * as the contract specifies; v1 tokens are ASCII, so this matters only for later
 * payload-bearing commands.
 */
class LineAssembler(private val capacity: Int = 512) {

    private val buffer = java.io.ByteArrayOutputStream()

    /** Appends received bytes and returns every line the append completed. */
    fun append(bytes: ByteArray): List<String> {
        val committed = ArrayList<String>(1)
        for (byte in bytes) {
            when (byte) {
                '\r'.code.toByte() -> continue
                '\n'.code.toByte() -> {
                    if (buffer.size() > 0) {
                        committed.add(buffer.toByteArray().toString(Charsets.UTF_8))
                    }
                    buffer.reset()
                }
                else -> {
                    if (buffer.size() >= capacity - 1) {
                        committed.add(buffer.toByteArray().toString(Charsets.UTF_8))
                        buffer.reset()
                    }
                    buffer.write(byte.toInt())
                }
            }
        }
        return committed
    }
}

/** One recording on the device, as reported by the SESSION event (contract v2). */
data class RemoteSession(
    val id: Long,
    val startUtc: Long,
    val durationMs: Long,
    val bytes: Long,
    val synced: Boolean,
)

/** One binary audio chunk from the TRANSFER characteristic (contract v2). */
data class TransferFrame(
    val sessionId: Long,
    val offset: Long,
    val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is TransferFrame && sessionId == other.sessionId &&
            offset == other.offset && payload.contentEquals(other.payload)

    override fun hashCode(): Int = (sessionId * 31 + offset).hashCode() * 31 + payload.contentHashCode()
}

/** Formats app→device control lines and parses device→app events. */
object SidecarProtocol {

    private const val PREFIX = "@@LACIA:"
    private const val STATE_EVENT = "STATE"

    fun hello(): String = "${PREFIX}HELLO"

    fun ping(): String = "${PREFIX}PING"

    fun setTime(unixSeconds: Long): String = "${PREFIX}TIME:$unixSeconds"

    fun beep(): String = "${PREFIX}BEEP"

    fun gainQuery(): String = "${PREFIX}GAIN?"

    fun setGain(db: Int): String = "${PREFIX}GAIN:$db"

    fun calibrate(): String = "${PREFIX}CAL"

    fun requestCalibration(offset: Long): String = "${PREFIX}CAL_REQ:$offset"

    fun setCapture(enabled: Boolean): String = "${PREFIX}REC:" + if (enabled) "ON" else "OFF"

    fun listSessions(): String = "${PREFIX}LIST"

    fun requestSession(sessionId: Long, offset: Long): String =
        "${PREFIX}SESSION_REQ:$sessionId:$offset"

    fun deleteSession(sessionId: Long): String = "${PREFIX}DELETE:$sessionId"

    fun markSynced(sessionId: Long): String = "${PREFIX}SYNCED:$sessionId"

    /**
     * Every `@@LACIA:` line the contract defines. Returns null for anything the
     * contract says to drop: wrong prefix, malformed fields, out-of-range values.
     * A null here is a log line, never a crash.
     */
    fun parseEvent(line: String): ParsedEvent? {
        if (!line.startsWith(PREFIX)) return null
        val rest = line.substring(PREFIX.length)
        if (rest == "PONG") return ParsedEvent.Pong
        val fields = rest.split(':')
        return when (fields[0]) {
            STATE_EVENT ->
                if (fields.size == 6 || fields.size == 7) {
                    parseStateFields(fields.subList(1, fields.size))?.let { ParsedEvent.State(it) }
                } else {
                    null
                }

            "REC" ->
                if (fields.size == 3) {
                    val state = fields[1]
                    val freeKb = fields[2].toLongOrNull()
                    if (state.isEmpty() || freeKb == null || freeKb < 0) null
                    else ParsedEvent.Rec(state, freeKb)
                } else {
                    null
                }

            "SESSION" ->
                if (fields.size == 6) {
                    val id = fields[1].toLongOrNull()?.takeIf { it > 0 }
                    val startUtc = fields[2].toLongOrNull()
                    val durationMs = fields[3].toLongOrNull()?.takeIf { it >= 0 }
                    val bytes = fields[4].toLongOrNull()?.takeIf { it >= 0 }
                    val synced = when (fields[5]) {
                        "0" -> false
                        "1" -> true
                        else -> null
                    }
                    if (id != null && startUtc != null && durationMs != null && bytes != null && synced != null) {
                        ParsedEvent.Session(RemoteSession(id, startUtc, durationMs, bytes, synced))
                    } else {
                        null
                    }
                } else {
                    null
                }

            "LIST_END" ->
                if (fields.size == 2) fields[1].toIntOrNull()?.takeIf { it >= 0 }?.let { ParsedEvent.ListEnd(it) }
                else null

            "SESSION_END" ->
                if (fields.size == 2) fields[1].toLongOrNull()?.takeIf { it > 0 }?.let { ParsedEvent.SessionEnd(it) }
                else null

            "DELETED" ->
                if (fields.size == 2) fields[1].toLongOrNull()?.takeIf { it > 0 }?.let { ParsedEvent.Deleted(it) }
                else null

            "SYNCED" ->
                if (fields.size == 2) fields[1].toLongOrNull()?.takeIf { it > 0 }?.let { ParsedEvent.Synced(it) }
                else null

            "GAIN" ->
                if (fields.size == 4) {
                    val total = fields[1].toIntOrNull()
                    val min = fields[2].toIntOrNull()
                    val max = fields[3].toIntOrNull()
                    if (total == null || min == null || max == null || min > max ||
                        total < min || total > max
                    ) {
                        null
                    } else {
                        ParsedEvent.Gain(total, min, max)
                    }
                } else {
                    null
                }

            "CAL" -> when {
                fields.size == 2 && fields[1] == "RECORDING" -> ParsedEvent.CalibrationStarted
                fields.size == 3 && fields[1] == "READY" ->
                    fields[2].toLongOrNull()?.takeIf { it > 0 }?.let { ParsedEvent.CalibrationReady(it) }
                else -> null
            }

            "CAL_END" ->
                if (fields.size == 2) fields[1].toLongOrNull()?.takeIf { it > 0 }?.let { ParsedEvent.CalibrationEnd(it) }
                else null

            "ERR" ->
                if (fields.size == 2 && fields[1].isNotEmpty()) ParsedEvent.Error(fields[1]) else null

            else -> null
        }
    }

    /**
     * TRANSFER notification payload: `[id u32 LE][offset u32 LE][len u16 LE][PCM]`
     * (contract v2). Rejects frames that could not be what the contract says.
     */
    fun parseTransferFrame(bytes: ByteArray): TransferFrame? {
        if (bytes.size < 10) return null
        val id = readU32(bytes, 0)
        val offset = readU32(bytes, 4)
        val length = (bytes[8].toInt() and 0xFF) or ((bytes[9].toInt() and 0xFF) shl 8)
        if (id == 0L || offset < 0 || length <= 0 || bytes.size < 10 + length) return null
        return TransferFrame(id, offset, bytes.copyOfRange(10, 10 + length))
    }

    private fun readU32(bytes: ByteArray, at: Int): Long =
        (bytes[at].toLong() and 0xFF) or
            ((bytes[at + 1].toLong() and 0xFF) shl 8) or
            ((bytes[at + 2].toLong() and 0xFF) shl 16) or
            ((bytes[at + 3].toLong() and 0xFF) shl 24)

    private fun parseStateFields(fields: List<String>): PeripheralState? {
        val kind = fields[0]
        if (kind.isEmpty()) return null
        // Only the literal ? means "the device does not know". An out-of-range
        // number means the sender is speaking a different dialect — reject the
        // whole line instead of quietly inventing an "unknown" battery.
        val batteryPercent = when (fields[1]) {
            "?" -> null
            else -> fields[1].toIntOrNull()?.takeIf { it in 0..100 } ?: return null
        }
        val charging = when (fields[2]) {
            "?" -> null
            "0" -> false
            "1" -> true
            else -> return null
        }
        val uptimeSeconds = fields[3].toLongOrNull() ?: return null
        if (uptimeSeconds < 0) return null
        val firmware = fields[4]
        if (firmware.isEmpty() || firmware.any { it == ':' || it == '\n' }) return null
        // v3 appends a comma-separated capability list; v1/v2 peers stop at six
        // fields and simply declare nothing.
        val declared = fields.getOrNull(5)
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        val capabilities = declared.mapNotNull(PeripheralCapability::parse).toSet()
        return PeripheralState(
            kind, batteryPercent, charging, uptimeSeconds, firmware, capabilities, declared,
        )
    }

    sealed interface ParsedEvent {
        data object Pong : ParsedEvent
        data class State(val state: PeripheralState) : ParsedEvent
        data class Rec(val state: String, val freeKb: Long) : ParsedEvent
        data class Session(val session: RemoteSession) : ParsedEvent
        data class ListEnd(val count: Int) : ParsedEvent
        data class SessionEnd(val sessionId: Long) : ParsedEvent
        data class Deleted(val sessionId: Long) : ParsedEvent
        data class Synced(val sessionId: Long) : ParsedEvent
        data class Gain(val totalDb: Int, val minDb: Int, val maxDb: Int) : ParsedEvent
        data object CalibrationStarted : ParsedEvent
        data class CalibrationReady(val bytes: Long) : ParsedEvent
        data class CalibrationEnd(val bytes: Long) : ParsedEvent
        data class Error(val code: String) : ParsedEvent
    }
}
