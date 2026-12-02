package com.noop.protocol

/**
 * Why a WHOOP 5/MG hello carried no firmware version: the body was not the one shape [HelloDecoder] decodes
 * (107 bytes, revision 1 or 3). The line carries the body length and the decoder's own bounded window, which
 * is the first 14 body bytes at most and stops before the identity blocks, so a capture from an undecoded
 * strap shows the shape without a serial, address or token in it.
 *
 * Deliberately does not guess a version: rendering unrelated bytes as firmware is worse than "unknown"
 * because it looks authoritative. The Swift twin `WhoopProtocol.firmwareGateDiagnostic` still reports a late
 * window and the name end; this side dropped both (see noop-android/PROVENANCE.md).
 */
fun firmwareGateDiagnostic(length: Int, hexWindow: String): String =
    "fw gate: no version decoded — hello body len=$length is not the decodable shape" +
        " (expected ${HelloDecoder.DECODED_LENGTH}, revision 1 or 3) hex[0..<${hexWindow.length / 2}]=$hexWindow"

/** Provenance source for unified WHOOP 5/MG firmware qualification (`GET_HELLO || DIS 0x2A26`). */
enum class FirmwareQualificationSource(val wireTag: String) {
    GET_HELLO("GET_HELLO"),
    DIS_0x2A26("DIS_0x2A26"),
    NONE("NONE"),
}

/**
 * Unified `(GET_HELLO || DIS 0x2A26)` firmware qualification outcome (`E-LIVE-04`).
 *
 * Keeps [HelloDecoder] strictly honest: an undecoded 109-byte `GET_HELLO` body remains
 * [HelloDecoder.Hello.Unknown] (`helloDecoded = false`, zero guessed offsets, zero identity bytes),
 * while GATT DIS `0x2A26` qualifies the firmware version with explicit [FirmwareQualificationSource.DIS_0x2A26]
 * provenance.
 */
data class FirmwareQualificationResult(
    val qualified: Boolean,
    val resolvedFirmware: String?,
    val source: FirmwareQualificationSource,
    val helloDecoded: Boolean,
    val helloLength: Int?,
    val diagnosticLine: String?,
)

/**
 * Unify WHOOP 5/MG firmware qualification across [hello] and GATT DIS `0x2A26` ([disFirmware]).
 *
 * Precedence:
 * 1. Decoded 107-byte `GET_HELLO` -> qualified via `GET_HELLO` (`helloDecoded = true`).
 * 2. Undecoded/pending/absent `GET_HELLO` + non-blank DIS `0x2A26` -> qualified via `DIS_0x2A26`
 *    (`helloDecoded = false`, no misleading `"no version decoded"` failure line).
 * 3. Neither available -> unqualified (`source = NONE`), preserving [firmwareGateDiagnostic] when
 *    [hello] is [HelloDecoder.Hello.Unknown].
 */
fun qualifyWhoop5Firmware(
    hello: HelloDecoder.Hello?,
    disFirmware: String?,
): FirmwareQualificationResult {
    val cleanDis = disFirmware?.trim()?.takeIf { it.isNotEmpty() }
    return when (hello) {
        is HelloDecoder.Hello.Decoded -> FirmwareQualificationResult(
            qualified = true,
            resolvedFirmware = hello.firmwareString,
            source = FirmwareQualificationSource.GET_HELLO,
            helloDecoded = true,
            helloLength = hello.length,
            diagnosticLine = null,
        )
        is HelloDecoder.Hello.Unknown -> if (cleanDis != null) {
            FirmwareQualificationResult(
                qualified = true,
                resolvedFirmware = cleanDis,
                source = FirmwareQualificationSource.DIS_0x2A26,
                helloDecoded = false,
                helloLength = hello.length,
                diagnosticLine = "fw gate: qualified via DIS_0x2A26 ($cleanDis) — hello body len=${hello.length}" +
                    " is undecoded (expected ${HelloDecoder.DECODED_LENGTH}, revision 1 or 3)" +
                    " hex[0..<${hello.hexWindow.length / 2}]=${hello.hexWindow}",
            )
        } else {
            FirmwareQualificationResult(
                qualified = false,
                resolvedFirmware = null,
                source = FirmwareQualificationSource.NONE,
                helloDecoded = false,
                helloLength = hello.length,
                diagnosticLine = firmwareGateDiagnostic(hello.length, hello.hexWindow),
            )
        }
        is HelloDecoder.Hello.Pending -> FirmwareQualificationResult(
            qualified = cleanDis != null,
            resolvedFirmware = cleanDis,
            source = if (cleanDis != null) FirmwareQualificationSource.DIS_0x2A26 else FirmwareQualificationSource.NONE,
            helloDecoded = false,
            helloLength = hello.length,
            diagnosticLine = null,
        )
        null -> FirmwareQualificationResult(
            qualified = cleanDis != null,
            resolvedFirmware = cleanDis,
            source = if (cleanDis != null) FirmwareQualificationSource.DIS_0x2A26 else FirmwareQualificationSource.NONE,
            helloDecoded = false,
            helloLength = null,
            diagnosticLine = null,
        )
    }
}
