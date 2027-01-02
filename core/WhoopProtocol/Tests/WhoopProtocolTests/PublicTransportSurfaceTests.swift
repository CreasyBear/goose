import Foundation
import XCTest
@testable import WhoopProtocol

final class PublicTransportSurfaceTests: XCTestCase {
    private struct IsolatedPolicySettings {
        var historyAckOffered: Bool = false
        var historyAck: Bool? = nil
        var persistentStrapWritesEnabled: Bool = false
        var ecgGateOptIn: Bool = false
        var broadcastHrOptIn: Bool = false
        var deepDataOptIn: Bool = false
        var disableRunInFlight: Bool = false
        var isMG: Bool = true
        var admittedHistoryReceipt: UUID? = nil

        var historyAckEnabled: Bool {
            historyAckOffered && historyAck == true
        }
    }

    private final class SyntheticTransportSink {
        static let forbiddenOpcodes: Set<UInt8> = [
            25, 29, 32, 33, 36, 37, 38, 45, 83, 99, 142, 143, 144, 155, 156, 157, 158, 159,
        ]
        static let historyAckOpcode: UInt8 = 23
        static let persistentWriteOpcodes: Set<UInt8> = [77, 119, 120, 140]

        private(set) var transmittedFrames: [[UInt8]] = []
        private(set) var transmittedOpcodes: [UInt8] = []
        private var seq: UInt8 = 1

        func submit(
            opcode: UInt8,
            payload: [UInt8] = [0x00],
            receipt: UUID? = nil,
            policy: IsolatedPolicySettings
        ) -> Bool {
            if Self.forbiddenOpcodes.contains(opcode) {
                return false
            }
            if opcode == Self.historyAckOpcode {
                guard policy.historyAckEnabled,
                      let receipt,
                      receipt == policy.admittedHistoryReceipt else {
                    return false
                }
            } else if opcode == DeviceConfigWriteGate.setDeviceConfigValueCmd {
                let isSafeBroadcastDisable = DeviceConfigWriteGate.keyName(inSendPayload: payload) == DeviceConfigWriteGate.broadcastHrKey
                    && DeviceConfigWriteGate.valueByte(inSendPayload: payload) == DeviceConfigWriteGate.disabledValue
                guard policy.persistentStrapWritesEnabled || isSafeBroadcastDisable else {
                    return false
                }
                guard DeviceConfigWriteGate.admitsSend(
                    opcode: opcode,
                    payload: payload,
                    ecgGateOptIn: policy.ecgGateOptIn,
                    isMG: policy.isMG,
                    broadcastHrOptIn: policy.broadcastHrOptIn
                ) else {
                    return false
                }
            } else if opcode == FeatureFlagWriteGate.setFeatureFlagValueCmd {
                let disableAllowed = FeatureFlagWriteGate.admitsDisableWrite(
                    opcode: opcode,
                    payload: payload,
                    disableRunInFlight: policy.disableRunInFlight
                )
                let enableAllowed = policy.persistentStrapWritesEnabled && FeatureFlagWriteGate.admitsEnableWrite(
                    opcode: opcode,
                    payload: payload,
                    deepDataOptIn: policy.deepDataOptIn
                )
                guard disableAllowed || enableAllowed else { return false }
            } else if Self.persistentWriteOpcodes.contains(opcode) {
                guard policy.persistentStrapWritesEnabled else { return false }
            }

            let nextSeq = seq
            seq &+= 1
            let frame = puffinCommandFrame(cmd: opcode, seq: nextSeq, payload: payload)
            guard verifyFrame(frame, family: .whoop5).ok else { return false }
            transmittedFrames.append(frame)
            transmittedOpcodes.append(opcode)
            return true
        }
    }

    func testSwiftTransportWriteSurface() {
        let sink = SyntheticTransportSink()
        let freshInstall = IsolatedPolicySettings()

        // Supported read-only config probes succeed and emit valid verified WHOOP 5 frames.
        for readOpcode in [DeviceConfigReadProbe.getDeviceConfigValueCmd, DeviceConfigReadProbe.getFeatureFlagValueCmd] {
            XCTAssertTrue(DeviceConfigReadProbe.isReadOnlyOpcode(readOpcode))
            let body = DeviceConfigReadProbe.requestBody(key: DeviceConfigReadProbe.deviceConfigDiscoveryKey)
            XCTAssertTrue(sink.submit(opcode: readOpcode, payload: body, policy: freshInstall))
        }
        XCTAssertEqual(sink.transmittedOpcodes, [121, 128])
        XCTAssertTrue(sink.transmittedFrames.allSatisfy { verifyFrame($0, family: .whoop5).ok })

        // Fresh install emits neither a history acknowledgement nor any persistent configuration write.
        let ecgEnablePayload = DeviceConfigWriteGate.writePayload(on: true)
        let r22Key = FeatureFlagWriteGate.r22Keys[0]
        let r22EnablePayload = [0x01] + Whoop5Config.payloadBody(
            name: r22Key,
            value: FeatureFlagWriteGate.enableValue(for: r22Key)!
        )
        XCTAssertFalse(DeviceConfigReadProbe.isReadOnlyOpcode(DeviceConfigWriteGate.setDeviceConfigValueCmd))
        XCTAssertFalse(DeviceConfigReadProbe.isReadOnlyOpcode(FeatureFlagWriteGate.setFeatureFlagValueCmd))
        XCTAssertFalse(sink.submit(opcode: SyntheticTransportSink.historyAckOpcode, receipt: UUID(), policy: freshInstall))
        XCTAssertFalse(sink.submit(opcode: DeviceConfigWriteGate.setDeviceConfigValueCmd, payload: ecgEnablePayload, policy: freshInstall))
        XCTAssertFalse(sink.submit(opcode: FeatureFlagWriteGate.setFeatureFlagValueCmd, payload: r22EnablePayload, policy: freshInstall))
        XCTAssertFalse(sink.submit(opcode: 77, payload: [0x01], policy: freshInstall))
        XCTAssertFalse(sink.submit(opcode: 140, payload: [0x01], policy: freshInstall))
        XCTAssertEqual(sink.transmittedOpcodes, [121, 128])

        // Forbidden command classes and out-of-scope config keys are denied before transport under every policy setting.
        let permissive = IsolatedPolicySettings(
            historyAckOffered: true,
            historyAck: true,
            persistentStrapWritesEnabled: true,
            ecgGateOptIn: true,
            broadcastHrOptIn: true,
            deepDataOptIn: true,
            disableRunInFlight: true,
            isMG: true,
            admittedHistoryReceipt: UUID()
        )
        for forbidden in SyntheticTransportSink.forbiddenOpcodes.sorted() {
            XCTAssertFalse(sink.submit(opcode: forbidden, policy: freshInstall), "opcode \(forbidden)")
            XCTAssertFalse(sink.submit(opcode: forbidden, policy: permissive), "opcode \(forbidden)")
        }
        for outOfScopeKey in DeviceConfigWriteGate.outOfScopeKeys {
            let blockedPayload = [0x01] + Whoop5Config.deviceConfigBody(name: outOfScopeKey, value: DeviceConfigWriteGate.enabledValue)
            XCTAssertFalse(sink.submit(opcode: DeviceConfigWriteGate.setDeviceConfigValueCmd, payload: blockedPayload, policy: permissive))
        }
        XCTAssertEqual(sink.transmittedOpcodes, [121, 128])
    }

    func testNegativeControlOptInReceiptAdmitsSingleAckAndRevocationHaltsWrites() {
        let sink = SyntheticTransportSink()
        let matchingReceipt = UUID()
        let foreignReceipt = UUID()
        var policy = IsolatedPolicySettings(
            historyAckOffered: true,
            historyAck: true,
            persistentStrapWritesEnabled: true,
            ecgGateOptIn: true,
            isMG: true,
            admittedHistoryReceipt: matchingReceipt
        )

        // Mismatched receipt is rejected; matching receipt emits exactly one history acknowledgement.
        XCTAssertFalse(sink.submit(opcode: SyntheticTransportSink.historyAckOpcode, receipt: foreignReceipt, policy: policy))
        XCTAssertTrue(sink.submit(opcode: SyntheticTransportSink.historyAckOpcode, receipt: matchingReceipt, policy: policy))
        XCTAssertEqual(sink.transmittedOpcodes, [23])

        // Eligible MG ECG-gate write succeeds once while opt-in and persistent writes are enabled.
        let ecgOn = DeviceConfigWriteGate.writePayload(on: true)
        XCTAssertTrue(sink.submit(opcode: DeviceConfigWriteGate.setDeviceConfigValueCmd, payload: ecgOn, policy: policy))
        XCTAssertEqual(sink.transmittedOpcodes, [23, 119])

        // Revoke consent before the next transfer: neither another history ack nor another persistent enable write is emitted.
        policy.historyAck = false
        policy.persistentStrapWritesEnabled = false
        policy.ecgGateOptIn = false
        XCTAssertFalse(sink.submit(opcode: SyntheticTransportSink.historyAckOpcode, receipt: matchingReceipt, policy: policy))
        XCTAssertFalse(sink.submit(opcode: DeviceConfigWriteGate.setDeviceConfigValueCmd, payload: ecgOn, policy: policy))
        XCTAssertEqual(sink.transmittedOpcodes, [23, 119])
    }
}
