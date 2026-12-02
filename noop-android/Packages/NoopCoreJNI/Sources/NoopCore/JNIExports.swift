package enum JNIText {
    package enum Acquisition { case decoded(String?), failed }

    package static func optional<T>(_ input: T?, decode: (T) -> String?) -> Acquisition {
        guard let input else { return .decoded(nil) }
        guard let text = decode(input) else { return .failed }
        return .decoded(text)
    }

    static func decode(_ units: UnsafeBufferPointer<UInt16>) -> String {
        String(decoding: units, as: UTF16.self)
    }

    static func encode<T>(_ value: String, _ consume: (UnsafePointer<UInt16>, Int32) -> T?) -> T? {
        var units = Array(value.utf16)
        guard let count = Int32(exactly: units.count) else { return nil }
        if units.isEmpty { units.append(0) }
        return units.withUnsafeBufferPointer { consume($0.baseAddress!, count) }
    }
}

#if os(Android)
import CJNI

// JNI entry points for com.noop.core.SwiftCore (android/app/src/main/java/com/noop/core/SwiftCore.kt). Each
// converts its Java arguments and calls the matching Bridge function; nothing else happens here.

@_cdecl("Java_com_noop_core_SwiftCore_recipeVersion")
public func jniRecipeVersion(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?) -> jint {
    Bridge.recipeVersion()
}

@_cdecl("Java_com_noop_core_SwiftCore_openStore")
public func jniOpenStore(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?, _ path: jstring?) -> jlong {
    guard let env, let path, let decoded = string(env, path) else { return -3 }
    return Bridge.openStore(path: decoded)
}
@_cdecl("Java_com_noop_core_SwiftCore_installMainActor")
public func jniInstallMainActor(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?) -> jint {
    noop_install_main_queue_drain()
}

@_cdecl("Java_com_noop_core_SwiftCore_scheduleMainActorProbe")
public func jniScheduleMainActorProbe(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?) {
    Bridge.scheduleMainActorProbe()
}

@_cdecl("Java_com_noop_core_SwiftCore_mainActorProbeRuns")
public func jniMainActorProbeRuns(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?) -> jint {
    Bridge.mainActorProbeRuns
}
@_cdecl("Java_com_noop_core_SwiftCore_mainActorProbeOnMainThread")
public func jniMainActorProbeOnMainThread(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?) -> jboolean {
    jboolean(Bridge.mainActorProbeOnMainThread ? JNI_TRUE : JNI_FALSE)
}
// MARK: - Shadow session (ShadowSession.swift)

private func bytes(_ env: UnsafeMutablePointer<JNIEnv?>, _ array: jbyteArray) -> [UInt8] {
    guard let fns = env.pointee?.pointee else { return [] }
    let count = Int(fns.GetArrayLength(env, array))
    guard count > 0 else { return [] }
    var out = [UInt8](repeating: 0, count: count)
    out.withUnsafeMutableBufferPointer { buffer in
        buffer.baseAddress!.withMemoryRebound(to: jbyte.self, capacity: count) {
            fns.GetByteArrayRegion(env, array, 0, jsize(count), $0)
        }
    }
    return out
}

private func string(_ env: UnsafeMutablePointer<JNIEnv?>, _ value: jstring) -> String? {
    guard let fns = env.pointee?.pointee else { return nil }
    let count = Int(fns.GetStringLength(env, value))
    guard let chars = fns.GetStringChars(env, value, nil) else { return nil }
    defer { fns.ReleaseStringChars(env, value, chars) }
    return JNIText.decode(UnsafeBufferPointer(start: chars, count: count))
}

@_cdecl("Java_com_noop_core_SwiftCore_shadowStart")
public func jniShadowStart(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?,
                           _ path: jstring?, _ deviceId: jstring?) -> jint {
    guard let env, let path, let deviceId, let p = string(env, path), let d = string(env, deviceId) else { return -3 }
    return ShadowSession.start(path: p, deviceId: d)
}

@_cdecl("Java_com_noop_core_SwiftCore_shadowFamily")
public func jniShadowFamily(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?, _ whoop5: jboolean) {
    ShadowSession.send(.family(whoop5: whoop5 != 0))
}

@_cdecl("Java_com_noop_core_SwiftCore_shadowClock")
public func jniShadowClock(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?, _ device: jlong, _ wall: jlong) {
    ShadowSession.send(.clock(device: Int(device), wall: Int(wall)))
}

@_cdecl("Java_com_noop_core_SwiftCore_shadowLiveFrame")
public func jniShadowLiveFrame(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?,
                               _ frame: jbyteArray?, _ receivedAt: jlong) -> jboolean {
    guard let env, let frame else { return jboolean(JNI_FALSE) }
    return jboolean(ShadowSession.send(.live(bytes(env, frame), receivedAt: Int(receivedAt))) ? JNI_TRUE : JNI_FALSE)
}

@_cdecl("Java_com_noop_core_SwiftCore_shadowOffloadBegin")
public func jniShadowOffloadBegin(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?,
                                 _ continued: jboolean) -> jboolean {
    jboolean(ShadowSession.send(.offloadBegin(continuedAfterRows: continued != 0)) ? JNI_TRUE : JNI_FALSE)
}

@_cdecl("Java_com_noop_core_SwiftCore_shadowOffloadFrame")
public func jniShadowOffloadFrame(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?, _ frame: jbyteArray?) {
    guard let env, let frame else { return }
    ShadowSession.send(.offload(bytes(env, frame)))
}

@_cdecl("Java_com_noop_core_SwiftCore_shadowBeginAttempt")
public func jniShadowBeginAttempt(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?,
                                _ attempt: jlong, _ continued: jboolean) -> jboolean {
    return jboolean(ShadowSession.beginAttempt(Int64(attempt), continued: continued != 0) ? JNI_TRUE : JNI_FALSE)
}

@_cdecl("Java_com_noop_core_SwiftCore_shadowOfferAttemptFrame")
public func jniShadowOfferAttemptFrame(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?,
                                _ attempt: jlong, _ frame: jbyteArray?) -> jboolean {
    guard let env, let frame else { return jboolean(JNI_FALSE) }
    return jboolean(ShadowSession.offer(Int64(attempt), frame: bytes(env, frame)) ? JNI_TRUE : JNI_FALSE)
}

@_cdecl("Java_com_noop_core_SwiftCore_shadowOfferAttemptEnd")
public func jniShadowOfferAttemptEnd(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?,
                                _ attempt: jlong, _ receipt: jlong, _ frame: jbyteArray?) -> jboolean {
    guard let env, let frame else { return jboolean(JNI_FALSE) }
    return jboolean(ShadowSession.offer(Int64(attempt), frame: bytes(env, frame), receipt: Int64(receipt)) ? JNI_TRUE : JNI_FALSE)
}

@_cdecl("Java_com_noop_core_SwiftCore_shadowAwaitReceipt")
public func jniShadowAwaitReceipt(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?,
                                _ attempt: jlong, _ receipt: jlong, _ timeoutMs: jlong) -> jboolean {
    return jboolean(ShadowSession.awaitReceipt(Int64(attempt), receipt: Int64(receipt), timeout: Double(timeoutMs) / 1000) ? JNI_TRUE : JNI_FALSE)
}

@_cdecl("Java_com_noop_core_SwiftCore_shadowOffloadEnded")
public func jniShadowOffloadEnded(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?,
                                _ attempt: jlong) {
    ShadowSession.endAttempt(Int64(attempt))
}

@_cdecl("Java_com_noop_core_SwiftCore_shadowFlush")
public func jniShadowFlush(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?) {
    ShadowSession.send(.flush)
}

@_cdecl("Java_com_noop_core_SwiftCore_shadowResetTally")
public func jniShadowResetTally(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?) {
    ShadowSession.send(.resetTally)
}

@_cdecl("Java_com_noop_core_SwiftCore_shadowAnalyzeAndWait")
public func jniShadowAnalyzeAndWait(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?, _ owner: jstring?, _ age: jint, _ sex: jstring?,
                             _ weightKg: jdouble, _ heightCm: jdouble, _ hrMaxOverride: jint,
                             _ effortBanister: jboolean, _ sleepStagerV2: jboolean, _ motionAwareWake: jboolean,
                             _ deepHrvWindow: jboolean, _ dayCycleMode: jstring?, _ healthspan: jboolean,
                             _ rhythmAge: jboolean, _ extras: jstring?) -> jboolean {
    guard let env, let owner, let device = string(env, owner), let sex, let s = string(env, sex),
          case .decoded(let cycle) = JNIText.optional(dayCycleMode, decode: { string(env, $0) }),
          case .decoded(let json) = JNIText.optional(extras, decode: { string(env, $0) }) else { return 0 }
    var settings = CoreAnalysis.Settings(effortBanister: effortBanister != 0, sleepStagerV2: sleepStagerV2 != 0,
                                         motionAwareWake: motionAwareWake != 0, deepHrvWindow: deepHrvWindow != 0,
                                         dayCycleMode: cycle,
                                         healthspan: healthspan != 0, rhythmAge: rhythmAge != 0)
    var profile = CoreAnalysis.Profile(age: Int(age), sex: s, weightKg: weightKg, heightCm: heightCm,
                                       hrMaxOverride: Int(hrMaxOverride))
    if let json { CoreAnalysis.applyExtras(json, to: &settings, profile: &profile) }
    return ShadowSession.queueAnalysis(owner: device, profile: profile, settings: settings)?.wait() == true ? 1 : 0
}

@_cdecl("Java_com_noop_core_SwiftCore_shadowAwaitQueuedEvents")
public func jniShadowAwaitQueuedEvents(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?) -> jboolean {
    jboolean(ShadowSession.awaitQueuedEvents() ? JNI_TRUE : JNI_FALSE)
}

@_cdecl("Java_com_noop_core_SwiftCore_shadowToday")
public func jniShadowToday(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?) -> jstring? {
    guard let env else { return nil }
    return json(env, ShadowSession.today)
}

@_cdecl("Java_com_noop_core_SwiftCore_shadowTally")
public func jniShadowTally(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?) -> jstring? {
    guard let env else { return nil }
    return json(env, ShadowSession.tally.line)
}
// MARK: - Reads for the screens (Android plan E-2): JSON, or null when no session runs or nothing is stored.
// They block the calling thread until the store answers, so Kotlin calls them off the main thread.

private func json(_ env: UnsafeMutablePointer<JNIEnv?>, _ value: String?) -> jstring? {
    guard let fns = env.pointee?.pointee, let value else { return nil }
    return JNIText.encode(value) { units, count in fns.NewString(env, units, count) }
}

@_cdecl("Java_com_noop_core_SwiftCore_readDay")
public func jniReadDay(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?, _ day: jstring?) -> jstring? {
    guard let env, let day, let d = string(env, day) else { return nil }
    return json(env, Bridge.readDay(d))
}

@_cdecl("Java_com_noop_core_SwiftCore_readNights")
public func jniReadNights(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?, _ from: jlong,
                          _ to: jlong) -> jstring? {
    guard let env else { return nil }
    return json(env, Bridge.readNights(from: Int(from), to: Int(to)))
}

@_cdecl("Java_com_noop_core_SwiftCore_readNaps")
public func jniReadNaps(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?, _ from: jlong,
                        _ to: jlong) -> jstring? {
    guard let env else { return nil }
    return json(env, Bridge.readNaps(from: Int(from), to: Int(to)))
}

@_cdecl("Java_com_noop_core_SwiftCore_readSeries")
public func jniReadSeries(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?, _ metric: jstring?,
                          _ from: jstring?, _ to: jstring?) -> jstring? {
    guard let env, let metric, let from, let to, let m = string(env, metric), let f = string(env, from),
          let t = string(env, to) else { return nil }
    return json(env, Bridge.readSeries(m, from: f, to: t))
}

@_cdecl("Java_com_noop_core_SwiftCore_seedDemo")
public func jniSeedDemo(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?) -> jint {
    jint(Bridge.seedDemo())
}

@_cdecl("Java_com_noop_core_SwiftCore_exportBackup")
public func jniExportBackup(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?, _ dest: jstring?, _ scratch: jstring?,
                            _ version: jstring?, _ build: jstring?, _ settings: jstring?) -> jstring? {
    guard let env, let dest, let scratch, let version, let build, let d = string(env, dest),
          let s = string(env, scratch), let v = string(env, version), let b = string(env, build) else { return nil }
    guard case .decoded(let hostSettings) = JNIText.optional(settings, decode: { string(env, $0) }) else { return nil }
    return json(env, Bridge.exportBackup(to: d, scratch: s, appVersion: v, appBuild: b, hostSettings: hostSettings))
}

@_cdecl("Java_com_noop_core_SwiftCore_importBackup")
public func jniImportBackup(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?, _ source: jstring?,
                            _ scratch: jstring?, _ allowOversize: jboolean) -> jstring? {
    guard let env, let source, let scratch, let src = string(env, source), let s = string(env, scratch) else { return nil }
    return json(env, Bridge.importBackup(from: src, scratch: s, allowOversize: allowOversize != 0))
}

@_cdecl("Java_com_noop_core_SwiftCore_shadowAwaitBanked")
public func jniShadowAwaitBanked(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?, _ endData: jbyteArray?,
                                 _ timeoutMs: jlong) -> jboolean {
    guard let env, let endData else { return 0 }
    return ShadowSession.awaitBanked(endData: bytes(env, endData), timeout: Double(timeoutMs) / 1000) ? 1 : 0
}

@_cdecl("Java_com_noop_core_SwiftCore_readHeartRate")
public func jniReadHeartRate(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?, _ from: jlong, _ to: jlong) -> jstring? {
    guard let env else { return nil }
    return json(env, Bridge.readHeartRate(from: Int(from), to: Int(to)))
}

@_cdecl("Java_com_noop_core_SwiftCore_call")
public func jniCall(_ env: UnsafeMutablePointer<JNIEnv?>?, _ cls: jclass?, _ op: jstring?, _ args: jstring?) -> jstring? {
    guard let env, let op, let args, let o = string(env, op), let a = string(env, args) else { return nil }
    return json(env, Bridge.call(o, a))
}
#endif
