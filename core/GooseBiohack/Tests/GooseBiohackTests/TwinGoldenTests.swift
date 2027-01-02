import Foundation
@testable import GooseBiohack
import Testing

// R6-01b-6b: `GooseBiohack/Twin` against `biohack-core/twin/*` through `twin_golden.json` (Kotlin-generated, synthetic).

private func twin() throws -> OrgJsonObject { try twinFixture("twin_golden.json") }

@Test func unlockLedgerMatchesKotlinOnSyntheticArchives() throws {
    let cases = try twin().arr("ledger").map { try $0.object() }
    #expect(cases.count == 6)
    for (i, c) in cases.enumerated() {
        let days = try c.arr("days").map { try dayFrom(try $0.object()) }
        let expected = try ledgerFrom(try c.obj("result"))
        let actual = ActivityUnlockLedger.evaluate(days)
        #expect(actual == expected, "ledger[\(i)] \(actual) vs Kotlin \(expected)")
        // Order independence: the reversed archive scores the same.
        #expect(ActivityUnlockLedger.evaluate(days.reversed()) == expected || Set(days.map(\.civilDateIso)).count != days.count,
                "ledger[\(i)] reversed")
    }
}

@Test func provenanceVerdictsAndDayModalitiesMatchKotlin() throws {
    let f = try twin().obj("provenance")
    for (sport, modality) in try f.v("classify").pairs() {
        #expect(WorkoutProvenanceVerifier.classifyModality(try sport.string()) == (try optEn(modality, TwinModality.self)), "\(sport)")
    }
    let verify = try f.arr("verify").map { try $0.array() }
    #expect(verify.count == 150)
    for row in verify {
        let w = try workoutFrom(try row[0].object())
        let verdict = switch WorkoutProvenanceVerifier.verify(w, morningChargePct: try row[1].optionalDouble()) {
        case .verified(let m, let tier): "VERIFIED:\(m.rawValue):\(tier)"
        case .rejected(let r): "REJECTED:\(r.rawValue)"
        }
        #expect(verdict == (try row[2].string()), "\(w)")
    }
    for row in try f.arr("days").map({ try $0.array() }) {
        let ws = try row[0].array().map { try workoutFrom(try $0.object()) }
        let mods = WorkoutProvenanceVerifier.resolveDayModalities(ws, morningChargePct: try row[1].optionalDouble())
        #expect(mods == Set(try row[2].array().map { try en($0, TwinModality.self) }))
    }
    for (xp, level) in try f.v("levelForXp").pairs() {
        #expect(ActivityUnlockLedger.levelForXp(try xp.long()) == (try level.int()), "levelForXp(\(xp))")
    }
}

@Test func stateMachineQuipAndMemoryMatchKotlinStepByStep() throws {
    let sequences = try twin().arr("stateMachine").map { try $0.object() }
    #expect(sequences.count == 4)
    var steps = 0
    for seq in sequences {
        var memory = TwinMachineMemory()
        for (k, raw) in try seq.arr("steps").enumerated() {
            let step = try raw.object()
            let snap = try twinSnapshot(try step.obj("snap"))
            let out = GooseTwinStateMachine.evaluate(memory, snap)
            let label = "seq \(try seq.int("sequence")) step \(k)"
            let planDiffs = try planDiff(out.plan, try step.obj("plan"))
            #expect(planDiffs.isEmpty, "\(label) plan \(planDiffs)")
            let memDiffs = try memoryDiff(out.memory, try step.arr("memory"))
            #expect(memDiffs.isEmpty, "\(label) \(memDiffs)")
            let quip = GooseQuipCompiler.compile(snap, out.plan)
            let q = try step.arr("quip")
            #expect(quip.text == (try q[0].string()), "\(label) quip")
            #expect(try quip.portal == (try en(q[1], QuipPortal.self)) && quip.portalBadgeLabel == (try q[2].optionalString())
                    && quip.actionableConfounder == (try optEn(q[3], ConfounderType.self)), "\(label) quip portal")
            // Replay from the Kotlin memory so one divergence cannot cascade.
            memory = try memoryFrom(try step.arr("memory"))
            steps += 1
        }
    }
    #expect(steps == 120)
}

@Test func schmittHysteresisTablesMatchKotlin() throws {
    let f = try twin().obj("schmitt")
    let minutes = Array(stride(from: 0, to: 1440, by: 5))
    func bits(_ xs: [Bool]) -> String { String(xs.map { $0 ? "1" : "0" }) }
    for row in try f.arr("nightWindow").map({ try $0.array() }) {
        let bed = try row[0].int()
        #expect(bits(minutes.map { SchmittHysteresisResolver.isInNightPreBedWindow(localMinuteOfDay: $0, plannedBedtimeMinuteOfDay: bed, inSleepWindow: false) })
                == (try row[1].string()), "night bed \(bed)")
        #expect(bits(minutes.map { SchmittHysteresisResolver.isInNightPreBedWindow(localMinuteOfDay: $0, plannedBedtimeMinuteOfDay: bed, inSleepWindow: true) })
                == (try row[2].string()), "night bed \(bed) in sleep")
    }
    for row in try f.arr("backdrop").map({ try $0.array() }) {
        let prev: TwinBackdropId = try en(row[0])
        let sail = try row[1].bool(), rest = try row[2].bool()
        let got = minutes.map {
            String(TwinBackdropId.allCases.firstIndex(of: SchmittHysteresisResolver.resolveBackdropWithHysteresis(
                prev: prev, localMinuteOfDay: $0, sailingStateActive: sail, sleepOrRestActive: rest))!)
        }.joined()
        #expect(got == (try row[3].string()), "backdrop \(prev) sail \(sail) rest \(rest)")
    }
    let elapsed = try f.arr("dwellElapsed").map { try $0.long() }
    for row in try f.arr("dwell").map({ try $0.array() }) {
        let cur: TwinStateId = try en(row[0])
        let got = TwinStateId.allCases.map { target in
            elapsed.map {
                String(TwinStateId.allCases.firstIndex(of: SchmittHysteresisResolver.resolveDwellLockedState(
                    current: cur, rawTarget: target, stateEnteredAtMs: 1_000_000, nowMs: 1_000_000 + $0))!)
            }.joined()
        }.joined(separator: "|")
        #expect(got == (try row[1].string()), "dwell from \(cur)")
    }
    let values = try f.arr("values").map { try $0.double() }
    let high = try f.arr("high").map { try $0.string() }
    let low = try f.arr("low").map { try $0.string() }
    for (i, prev) in [false, true].enumerated() {
        #expect(bits(try values.map { try SchmittHysteresisResolver.schmittHigh(prev: prev, value: $0, enterAtOrAbove: 28, exitAtOrBelow: 22) }) == high[i])
        #expect(bits(try values.map { try SchmittHysteresisResolver.schmittLow(prev: prev, value: $0, enterBelow: 34, exitAtOrAbove: 36) }) == low[i])
    }
    for row in try f.arr("meal").map({ try $0.array() }) {
        let e = try row[0].optionalLong()
        #expect(SchmittHysteresisResolver.schmittMealElapsed(prev: false, elapsedSec: e) == (try row[1].bool()), "meal \(e as Any)")
        #expect(SchmittHysteresisResolver.schmittMealElapsed(prev: true, elapsedSec: e) == (try row[2].bool()), "meal latched \(e as Any)")
    }
}

@Test func pocketPondReplaysKotlinScenarios() throws {
    let scenarios = try twin().arr("pond").map { try $0.object() }
    #expect(scenarios.count == 8)
    var records = 0, exactFloatStates = 0
    for (i, sc) in scenarios.enumerated() {
        let label = "pond[\(i)]"
        let inp = try sc.obj("inputs")
        let inputs = PondLandmarkUnlockInputs(
            ledger: try ledgerFrom(try inp.obj("ledger")), activeStackCount: try inp.int("activeStackCount"),
            trialCount: try inp.int("trialCount"), biomarkerPanelCount: try inp.int("biomarkerPanelCount"),
            sailingSessionCount: try inp.int("sailingSessionCount"), hasCustomCaffeineHalfLife: try inp.bool("hasCustomCaffeineHalfLife"))
        let snap = try twinSnapshot(try sc.obj("snap"))
        let plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        let pd = try planDiff(plan, try sc.obj("plan"))
        #expect(pd.isEmpty, "\(label) plan \(pd)")
        let seed = GoosePondWorldEngine.parseVaultSeed(try sc.str("seedHex"))
        #expect(seed == (try sc.long("seed")), "\(label) seed")

        let landmarks = GoosePondWorldEngine.projectLandmarks(inputs, snap)
        for row in try sc.arr("landmarks").map({ try $0.array() }) {
            let id: PondLandmarkId = try en(row[0])
            let s = landmarks[id]
            #expect(try s?.slot == (try en(row[1], PondSlotId.self)) && s?.tier == (try row[2].int()) && s?.isAutoKindled == (try row[3].bool())
                    && s?.metricSummary == (try row[4].string()) && s?.plaqueCopy == (try row[5].string()), "\(label) \(id) \(s as Any)")
        }
        let cameo = GoosePondWorldEngine.resolveNocturnalCameo(snap, landmarks, vaultSeed: seed)
        let ec = try sc.arr("cameo")
        #expect(try cameo.species == (try en(ec[0], PondCameoSpecies.self)) && floatClose(cameo.x, try ec[1].floatBits())
                && floatClose(cameo.y, try ec[2].floatBits()) && cameo.facingDir == (try ec[3].int())
                && cameo.fieldNote == (try ec[4].optionalString()) && cameo.hasCompanionFrog == (try ec[5].bool()), "\(label) cameo \(cameo)")
        #expect(GoosePondWorldEngine.resolveEcologyTier(snap) == (try sc.e("ecology")), "\(label) ecology")
        #expect(GoosePondWorldEngine.isNightBackdrop(snap, plan) == (try sc.bool("isNight")), "\(label) night")

        var state = GoosePondWorldEngine.initialState(snap, plan, landmarks, vaultSeed: seed)
        let initial = try pondStateFrom(try sc.arr("initial"))
        #expect(pondStateDiff(state, initial).isEmpty, "\(label) initial \(pondStateDiff(state, initial))")
        state = initial
        for (k, raw) in try sc.arr("steps").enumerated() {
            let rec = try raw.array()
            let kind = try rec[0].string()
            let expected: PondWorldState
            let actual: PondWorldState
            if kind == "step" {
                expected = try pondStateFrom(try rec[1].array())
                actual = GoosePondWorldEngine.step(state, snap, plan, landmarks, vaultSeed: seed)
            } else {
                let outcome = try rec[rec.count - 1].array()
                expected = try pondStateFrom(try outcome[0].array())
                let o = kind == "tap"
                    ? GoosePondWorldEngine.onTap(state, tapWorldX: try rec[1].floatBits(), tapWorldY: try rec[2].floatBits(), snap, plan, landmarks)
                    : GoosePondWorldEngine.selectLandmark(state, try en(.string(String(kind.dropFirst(7)))), snap, plan, landmarks)
                actual = o.state
                #expect(try o.targetKind == (try en(outcome[1], PondTapTargetKind.self)) && focusName(o.focus) == (try outcome[2].string())
                        && o.piezoCue == (try en(outcome[3], PiezoCueId.self)), "\(label) \(k) \(kind) outcome")
            }
            let diff = pondStateDiff(actual, expected)
            #expect(diff.isEmpty, "\(label) record \(k) \(kind): \(diff)")
            if diff.isEmpty && actual == expected { exactFloatStates += 1 }
            for frames in [1, 4, 6] {
                #expect(GoosePondWorldEngine.spriteFrameIndex(actual, frames) == GoosePondWorldEngine.spriteFrameIndex(expected, frames))
            }
            state = expected
            records += 1
        }

        let eff = GoosePondWorldEngine.effectivePondRenderPlan(plan, state, landmarks)
        let ed = try planDiff(eff, try sc.obj("effectivePlan"))
        #expect(ed.isEmpty, "\(label) effective plan \(ed)")
        for row in try sc.arr("cards").map({ try $0.array() }) {
            let name = try row[0].string()
            let focus: PondInspectorFocus = name == "GOOSE" ? .goose : name == "CAMEO" ? .cameo
                : .landmark(try en(.string(String(name.dropFirst(9)))))
            let card = GoosePondWorldEngine.compileInspectorCard(focus, state, snap, plan, landmarks)
            #expect(try card.kicker == (try row[1].string()) && card.title == (try row[2].string()) && card.subtitle == (try row[3].string())
                    && card.body == (try row[4].string()) && card.portal == (try en(row[5], QuipPortal.self))
                    && card.portalBadgeLabel == (try row[6].optionalString()), "\(label) card \(name) \(card)")
        }
    }
    #expect(records == 480)
    #expect(exactFloatStates == records, "pond states bit-exact \(exactFloatStates)/\(records)")
}

@Test func pondGeometryDepthViewportAndSeedsMatchKotlin() throws {
    let f = try twin().obj("pondGeometry")
    let xs = try f.floats("depthXs"), ys = try f.floats("depthYs")
    let depth = try f.arr("depth").map { try $0.array().map { try $0.floatBits() } }
    let swim = try f.strings("swim")
    var exact = 0, total = 0
    for (j, y) in ys.enumerated() {
        var row = ""
        for (i, x) in xs.enumerated() {
            let d = GoosePondWorldEngine.pondSignedDepth(x, y)
            #expect(floatClose(d, depth[j][i]), "depth(\(x), \(y)) \(d) vs Kotlin \(depth[j][i])")
            total += 1
            if d.bitPattern == depth[j][i].bitPattern { exact += 1 }
            row += String((GoosePondWorldEngine.isGooseSwimmingAt(x, y) ? 1 : 0) + (GoosePondWorldEngine.isGooseSwimmingAt(x, y, sailingPierUnlocked: true) ? 2 : 0))
        }
        #expect(row == swim[j], "swim row y=\(y)")
    }
    #expect(total == 2_015)
    #expect(exact * 100 >= total * 99, "depth bit-exact \(exact)/\(total)")
    for row in try f.arr("viewport").map({ try $0.array() }) {
        let z = try row[0].floatBits()
        let got = [GoosePondWorldEngine.viewportSrcX(z), GoosePondWorldEngine.viewportSrcY(z), GoosePondWorldEngine.viewportSrcWidth(z),
                   GoosePondWorldEngine.viewportSrcHeight(z)]
        #expect(got.map(\.bitPattern) == (try row[1...].map { try $0.floatBits().bitPattern }), "viewport \(z)")
    }
    for (t, idx) in try f.v("rippleFrames").pairs() {
        #expect(GoosePondWorldEngine.tapRippleFrameIndex(try t.int()) == (try idx.int()))
    }
    for (hex, seed) in try f.v("seeds").pairs() {
        #expect(GoosePondWorldEngine.parseVaultSeed(try hex.string()) == (try seed.long()), "seed \(hex)")
    }
}

@Test func twinAndPondAtlasLookupsMatchKotlin() throws {
    let f = try twin().obj("atlas")
    for row in try f.arr("anims").map({ try $0.array() }) {
        let anim: TwinBaseAnim = try en(row[0])
        for fr in try row[1].array().map({ try $0.array() }) {
            let frame = try fr[0].int()
            let w = GooseTwinAtlasLut.socketWord(anim, frame)
            #expect(w == (try fr[1].long()), "\(anim) frame \(frame)")
            let xy = try fr[2].array().map { try $0.array().map { try $0.int() } }
            for (k, slot) in (-1...8).enumerated() {
                #expect([GooseTwinAtlasLut.socketX(w, slot), GooseTwinAtlasLut.socketY(w, slot)] == xy[k], "\(anim) slot \(slot)")
            }
            #expect(try GooseTwinAtlasLut.headPitch(w) == (try fr[3].int()) && GooseTwinAtlasLut.footPhase(w) == (try fr[4].int()))
            #expect(GooseTwinAtlasLut.animUvRect(anim, frame) == (try fr[5].long()), "\(anim) uv \(frame)")
        }
    }
    for row in try f.arr("props").map({ try $0.array() }) {
        let p: TwinProp = try en(row[0])
        #expect(try GooseTwinAtlasLut.propBaseX(p) == (try row[1].int()) && GooseTwinAtlasLut.propSrcY(p) == (try row[2].int())
                && GooseTwinAtlasLut.propFrameCount(p) == (try row[3].int()) && GooseTwinAtlasLut.propSizePx(p) == (try row[4].int())
                && GooseTwinAtlasLut.propSocket(p) == (try en(row[5], TwinSocket.self))
                && GooseTwinAtlasLut.propUsesSignalAccent(p) == (try row[6].bool()), "\(p)")
        #expect((-3...4).map { GooseTwinAtlasLut.propUvRect(p, $0) } == (try row[7].array().map { try $0.long() }), "\(p) uv")
    }
    for row in try f.arr("ambient").map({ try $0.array() }) {
        let fx: TwinAmbientFx = try en(row[0])
        #expect((-3...4).map { GooseTwinAtlasLut.ambientFxUvRect(fx, $0) } == (try row[1].array().map { try $0.long() }), "\(fx)")
    }
    for (b, uv) in try f.v("backdrops").pairs() {
        #expect(GooseTwinAtlasLut.backdropUvRect(try en(b)) == (try uv.long()))
    }
    for row in try f.arr("uvUnpack").map({ try $0.array() }) {
        let w = try row[0].long()
        #expect([GooseTwinAtlasLut.uvX(w), GooseTwinAtlasLut.uvY(w), GooseTwinAtlasLut.uvWidth(w), GooseTwinAtlasLut.uvHeight(w)]
                == (try row[1...].map { try $0.int() }))
    }
    for row in try f.arr("packSocketWord").map({ try $0.array() }) {
        let a = try row[0].array().map { try $0.int() }
        let w = try GooseTwinAtlasLut.packSocketWord(headX: a[0], headY: a[1], beakX: a[2], beakY: a[3], backX: a[4], backY: a[5],
                                                     feetX: a[6], feetY: a[7], mountX: a[8], mountY: a[9], auraX: a[10], auraY: a[11],
                                                     headPitch: a[12], footPhase: a[13])
        #expect(w == (try row[1].long()), "pack \(a)")
    }
    for (b, uv) in try f.v("pondBackdrops").pairs() {
        #expect(GoosePondAtlasLut.backdropUvRect(try en(b)) == (try uv.long()))
    }
    for (t, uvs) in try f.v("pondLandmarks").pairs() {
        let tile: PondLandmarkTile = try en(t)
        #expect((-1...5).map { GoosePondAtlasLut.landmarkUvRect(tile, $0) } == (try uvs.array().map { try $0.long() }), "\(tile)")
    }
    for (s, uvs) in try f.v("pondSprites").pairs() {
        let sprite: PondSpriteTile = try en(s)
        #expect((-2...4).map { GoosePondAtlasLut.spriteUvRect(sprite, $0) } == (try uvs.array().map { try $0.long() }), "\(sprite)")
    }
}

@Test func pondSceneProjectionClassifyAndRasterMatchKotlin() throws {
    let cases = try twin().arr("scene").map { try $0.object() }
    #expect(cases.count == 8)
    for c in cases {
        let size = try c.arr("size").map { try $0.int() }
        let p = PondSceneProjection.create(width: size[0], height: size[1], reserveBottom: size[2], reserveEnd: size[3])
        guard let pj = try c.v("projection").isJsonNull ? nil : try c.arr("projection") else {
            #expect(p == nil, "size \(size) should not project")
            continue
        }
        guard let p else {
            Issue.record("size \(size) did not project")
            continue
        }
        #expect([p.scale, p.columns, p.rows, p.playColumns, p.playRows] == (try pj[0..<5].map { try $0.int() }), "size \(size)")
        #expect(try parityClose(p.tallBlend, try pj[5].double()) && p.knotRows == (try pj[6].array().map { try $0.int() })
                && p.gooseScale == (try pj[7].int()) && p.horizonRow == (try pj[8].int()), "size \(size) knots \(p.knotRows)")
        for row in try c.arr("project").map({ try $0.array() }) {
            let x = try row[0].floatBits(), y = try row[1].floatBits()
            let pt = p.project(x, y)
            #expect(try floatClose(pt.x, try row[2].floatBits()) && floatClose(pt.y, try row[3].floatBits())
                    && floatClose(p.projectColumn(x), try row[4].floatBits()) && floatClose(p.projectRow(y), try row[5].floatBits()),
                    "size \(size) project(\(x), \(y))")
        }
        for row in try c.arr("inverse").map({ try $0.array() }) {
            let pt = p.inverse(try row[0].floatBits(), try row[1].floatBits())
            #expect(try floatClose(pt.x, try row[2].floatBits()) && floatClose(pt.y, try row[3].floatBits()), "size \(size) inverse")
        }
        for row in try c.arr("cells").map({ try $0.array() }) {
            let col = try row[0].int(), r = try row[1].int()
            let pt = p.worldAtCell(col, r)
            #expect(try floatClose(pt.x, try row[2].floatBits()) && floatClose(pt.y, try row[3].floatBits())
                    && p.isPlayable(col, r) == (try row[4].bool())
                    && floatClose(GoosePondBackdropRaster.signedDepthAt(p, col, r), try row[5].floatBits()), "size \(size) cell \(col),\(r)")
        }
        let goose = PondSceneRect.centered(p.project(96, 77), size: 12 * p.scale)
        #expect([goose.left, goose.top, goose.width, goose.height] == (try c.arr("goose").map { try $0.int() }))
        let cameos = [PondSceneRect.centered(p.project(82, 64), size: 10 * p.scale)]
        let hits = PondLandmarkId.allCases.map { lm in
            let anchor = p.project(Float(lm.defaultSlot.anchorX), Float(lm.defaultSlot.anchorY))
            return PondLandmarkHitBox(id: lm, anchor: anchor, rect: PondSceneRect.centered(anchor, size: 24 * p.scale))
        }
        for row in try c.arr("classify").map({ try $0.array() }) {
            let pt = PondScenePoint(try row[0].floatBits(), try row[1].floatBits())
            let cell = try row[2].array().map { try $0.int() }
            let gotCell = pt.x.isFinite ? [p.cellAt(pt).column, p.cellAt(pt).row] : cell
            #expect(gotCell == cell, "size \(size) cell of \(pt)")
            let hit = p.classify(pt, minimumTouchPx: 44, goose: goose, cameos: cameos, landmarks: hits)
            let got: String = switch hit {
            case nil: "null"
            case .goose?: "GOOSE"
            case .cameo?: "CAMEO"
            case .landmark(let id)?: "LANDMARK:\(id.rawValue)"
            case .ground(let w)?: "\(w.x.bitPattern),\(w.y.bitPattern)"
            }
            let want: String = try row[3].isJsonNull ? "null" : (try? row[3].string())
                ?? (try row[3].array().map { "\(try $0.floatBits().bitPattern)" }.joined(separator: ","))
            #expect(got == want, "size \(size) classify \(pt)")
        }
        for r in try c.arr("rasters").map({ try $0.array() }) {
            let night = try r[0].bool()
            let px = GoosePondBackdropRaster.rasterize(p, night: night)
            let counts = (0...3).map { code in px.filter { $0 == code }.count }
            #expect(counts == (try r[2].array().map { try $0.int() }), "size \(size) night \(night) counts")
            #expect(Sha256.hex(px) == (try r[1].string()), "size \(size) night \(night) sha")
            if let digits = try r[3].optionalString() {
                #expect(String(px.map { Character(String($0)) }) == digits, "size \(size) night \(night) raster")
            }
        }
    }
}

@Test func twinEnginesAreSendableAcrossDetachedTasks() async throws {
    let f = try twin()
    let snap = try twinSnapshot(try f.arr("stateMachine")[0].object().arr("steps")[0].object().obj("snap"))
    let local = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap)
    let detached = await Task.detached { GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap) }.value
    #expect(local == detached)
    let landmarks = GoosePondWorldEngine.projectLandmarks(PondLandmarkUnlockInputs(ledger: UnlockLedgerEvaluation()), snap)
    let state = await Task.detached {
        GoosePondWorldEngine.step(PondWorldState(), snap, local.plan, landmarks, vaultSeed: 42)
    }.value
    #expect(state == GoosePondWorldEngine.step(PondWorldState(), snap, local.plan, landmarks, vaultSeed: 42))
}
