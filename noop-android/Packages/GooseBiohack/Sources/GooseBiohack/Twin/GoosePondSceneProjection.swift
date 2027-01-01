import Foundation

// `twin/GoosePondSceneProjection.kt`: the integer-scaled projection from the `192x120` pond world onto a screen grid,
// its hit testing, and the Bayer backdrop rasterizer (`compile_pond_backdrops` in `tools/build_goose_pond_atlas.py`).
// Geometry is in physical pixels except the logical grid and world coordinates; world maths stays `Float` (H6).

public struct PondScenePoint: Sendable, Hashable {
    public var x: Float
    public var y: Float

    public init(_ x: Float, _ y: Float) {
        self.x = x
        self.y = y
    }
}

public struct PondSceneRect: Sendable, Hashable {
    public var left: Int
    public var top: Int
    public var width: Int
    public var height: Int

    public init(left: Int, top: Int, width: Int, height: Int) {
        self.left = left
        self.top = top
        self.width = width
        self.height = height
    }

    /// Hit test, grown symmetrically to at least `minimum` on each axis.
    public func contains(_ point: PondScenePoint, minimum: Float) -> Bool {
        let dx = (minimum - Float(width)).coerceAtLeast(0) / 2
        let dy = (minimum - Float(height)).coerceAtLeast(0) / 2
        return point.x >= Float(left) - dx && point.x < Float(left + width) + dx
            && point.y >= Float(top) - dy && point.y < Float(top + height) + dy
    }

    public static func centered(_ anchor: PondScenePoint, size: Int) -> PondSceneRect {
        PondSceneRect(left: anchor.x.kotlinRoundToInt - size / 2, top: anchor.y.kotlinRoundToInt - size / 2, width: size, height: size)
    }
}

public enum PondSceneHit: Sendable, Hashable {
    case goose
    case cameo
    case landmark(PondLandmarkId)
    case ground(PondScenePoint)
}

public struct PondLandmarkHitBox: Sendable, Hashable {
    public var id: PondLandmarkId
    public var anchor: PondScenePoint
    public var rect: PondSceneRect

    public init(id: PondLandmarkId, anchor: PondScenePoint, rect: PondSceneRect) {
        self.id = id
        self.anchor = anchor
        self.rect = rect
    }
}

public struct PondSceneProjection: Sendable, Hashable {
    public let scale: Int
    public let columns: Int
    public let rows: Int
    public let playColumns: Int
    public let playRows: Int
    public let tallBlend: Double
    public let knotRows: [Int]

    private static let worldWidth = 192
    private static let worldHeight = 120
    private static let worldY = [0, 22, 36, 94, worldHeight]
    private static let tallFractions = [0.0, 0.20, 0.30, 0.76, 1.0]

    public var gooseScale: Int { (0.45 * Float(scale)).kotlinRoundToInt.coerceAtLeast(1) }
    public var horizonRow: Int { knotRows[1] }

    public static func create(width: Int, height: Int, reserveBottom: Int = 0, reserveEnd: Int = 0) -> PondSceneProjection? {
        let playWidth = width - reserveEnd
        let playHeight = height - reserveBottom
        // Five distinct knots cannot fit in fewer than four rows.
        if playWidth <= 0 || playHeight < 4 { return nil }
        let scale = min(playWidth / worldWidth, playHeight / worldHeight).coerceAtLeast(1)
        let playRows = playHeight / scale
        let blend = ((Double(playHeight) / Double(playWidth) - 1) / (19.5 / 9 - 1)).coerceIn(0.0, 1.0)
        var knots: [Int] = []
        for (i, y) in worldY.enumerated() {
            let fraction = Double(y) / Double(worldHeight)
            let row = (Double(playRows) * (fraction + (tallFractions[i] - fraction) * blend)).kotlinRoundToInt
            let lo = i == 0 ? 0 : knots[knots.count - 1] + 1
            knots.append(min(max(row, lo), playRows - (worldY.count - 1 - i)))
        }
        return PondSceneProjection(scale: scale, columns: (width - 1) / scale + 1, rows: (height - 1) / scale + 1,
                                   playColumns: playWidth / scale, playRows: playRows, tallBlend: blend, knotRows: knots)
    }

    private init(scale: Int, columns: Int, rows: Int, playColumns: Int, playRows: Int, tallBlend: Double, knotRows: [Int]) {
        self.scale = scale
        self.columns = columns
        self.rows = rows
        self.playColumns = playColumns
        self.playRows = playRows
        self.tallBlend = tallBlend
        self.knotRows = knotRows
    }

    public func project(_ x: Float, _ y: Float) -> PondScenePoint {
        PondScenePoint(Float(projectColumn(x).kotlinRoundToInt) * Float(scale), Float(projectRow(y).kotlinRoundToInt) * Float(scale))
    }

    func projectColumn(_ x: Float) -> Float { x * Float(playColumns) / Float(Self.worldWidth) }

    func projectRow(_ y: Float) -> Float {
        let i = Self.segment(y, Self.worldY)
        return Self.interpolate(y, Self.worldY[i], Self.worldY[i + 1], knotRows[i], knotRows[i + 1])
    }

    package func inverse(_ column: Float, _ row: Float) -> PondScenePoint {
        let i = Self.segment(row, knotRows)
        return PondScenePoint(column * Float(Self.worldWidth) / Float(playColumns),
                              Self.interpolate(row, knotRows[i], knotRows[i + 1], Self.worldY[i], Self.worldY[i + 1]))
    }

    /// Atlas samples are indexed by texel centre: world `(0, 0)` is the centre of the first texel.
    public func worldAtCell(_ column: Int, _ row: Int) -> PondScenePoint {
        let p = inverse(Float(column) + 0.5, Float(row) + 0.5)
        return PondScenePoint(p.x - 0.5, p.y - 0.5)
    }

    public func isPlayable(_ column: Int, _ row: Int) -> Bool {
        (0..<playColumns).contains(column) && row >= horizonRow && row < playRows
    }

    public func cellAt(_ point: PondScenePoint) -> (column: Int, row: Int) {
        ((point.x / Float(scale)).rounded(.down).kotlinToInt, (point.y / Float(scale)).rounded(.down).kotlinToInt)
    }

    public func classify(_ point: PondScenePoint, minimumTouchPx: Float, goose: PondSceneRect, cameos: [PondSceneRect],
                         landmarks: [PondLandmarkHitBox]) -> PondSceneHit? {
        if !point.x.isFinite || !point.y.isFinite { return nil }
        let (column, row) = cellAt(point)
        if !isPlayable(column, row) { return nil }
        if goose.contains(point, minimum: minimumTouchPx) { return .goose }
        if cameos.contains(where: { $0.contains(point, minimum: minimumTouchPx) }) { return .cameo }
        func d2(_ h: PondLandmarkHitBox) -> Float {
            let dx = h.anchor.x - point.x, dy = h.anchor.y - point.y
            return dx * dx + dy * dy
        }
        // Kotlin `minByOrNull`: the first of equal minima wins, as Swift `min(by:)` keeps it.
        if let hit = landmarks.filter({ $0.rect.contains(point, minimum: minimumTouchPx) }).min(by: { d2($0) < d2($1) }) {
            return .landmark(hit.id)
        }
        return .ground(worldAtCell(column, row))
    }

    private static func segment(_ value: Float, _ knots: [Int]) -> Int {
        for i in 1..<(knots.count - 1) where value < Float(knots[i]) { return i - 1 }
        return knots.count - 2
    }

    private static func interpolate(_ value: Float, _ from: Int, _ to: Int, _ start: Int, _ end: Int) -> Float {
        Float(start) + (value - Float(from)) * Float(end - start) / Float(to - from)
    }
}

public enum GoosePondBackdropRaster {
    private static let bayer = [0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5]
    private static let stars = [(14, 6), (38, 12), (62, 5), (88, 9), (114, 4), (138, 11), (168, 6), (182, 14), (50, 16), (154, 15)]

    /// One 2-bit palette code per cell, row-major.
    public static func rasterize(_ projection: PondSceneProjection, night: Bool) -> [UInt8] {
        rasterize(projection, night: night, checkActive: {})
    }

    /// `checkActive` runs once per row so a caller can cancel by throwing.
    public static func rasterize(_ projection: PondSceneProjection, night: Bool, checkActive: () throws -> Void) rethrows -> [UInt8] {
        var pixels = [UInt8](repeating: 0, count: projection.columns * projection.rows)
        for row in 0..<projection.rows {
            try checkActive()
            for column in 0..<projection.columns {
                let point = projection.worldAtCell(column, row)
                let threshold = (Double(bayer[(row & 3) * 4 + (column & 3)]) + 0.5) / 16
                let code: Int
                if column >= projection.playColumns || row >= projection.playRows {
                    code = bankCode(night, 1, 0, threshold, false)
                } else if row < projection.horizonRow {
                    let light = night ? Double(point.y - 12) / 10.0 * 0.16 : Double(point.y) / 22.0 * 0.20
                    code = light > threshold ? 1 : 0
                } else if row == projection.horizonRow {
                    code = (column + row) % 2 == 0 ? 1 : 0
                } else {
                    code = terrainCode(point, column, row, night, threshold)
                }
                pixels[row * projection.columns + column] = UInt8(code)
            }
        }
        stampSky(projection, night, &pixels)
        return pixels
    }

    public static func signedDepthAt(_ projection: PondSceneProjection, _ column: Int, _ row: Int) -> Float {
        if !projection.isPlayable(column, row) { return -1 }
        let point = projection.worldAtCell(column, row)
        return GoosePondWorldEngine.pondSignedDepth(point.x, point.y)
    }

    private static func terrainCode(_ point: PondScenePoint, _ column: Int, _ row: Int, _ night: Bool, _ threshold: Double) -> Int {
        let depth = GoosePondWorldEngine.pondSignedDepth(point.x, point.y)
        let crest = row % 7 == 0 && (column + row * 3) % 13 < 3
        if depth <= 0 { return bankCode(night, -depth, point.y, threshold, (column + row) % 3 == 0) }
        if depth < 0.055 { return 0.22 > threshold ? 2 : (0.68 > threshold ? 1 : 0) }
        if depth < 0.20 { return (night ? 0.14 : 0.24) > threshold ? 1 : 0 }
        if crest { return night ? 1 : 2 }
        return (night ? 0.06 : 0.12) > threshold ? 1 : 0
    }

    private static func bankCode(_ night: Bool, _ distance: Float, _ y: Float, _ threshold: Double, _ pathPhase: Bool) -> Int {
        if y >= 34 && distance > 0.22 && distance < 0.31 && pathPhase && 0.38 > threshold { return night ? 1 : 2 }
        let turf = (night ? 0.10 : 0.22) + (distance < 0.10 ? 0.14 : 0.0)
        return turf > threshold ? 1 : 0
    }

    private static func stampSky(_ p: PondSceneProjection, _ night: Bool, _ pixels: inout [UInt8]) {
        func pixel(_ x: Int, _ y: Int, _ dx: Int, _ dy: Int, _ code: UInt8) {
            let column = p.projectColumn(Float(x)).kotlinRoundToInt + dx
            let row = p.projectRow(Float(y)).kotlinRoundToInt + dy
            if column >= 0 && column < p.playColumns && row >= 0 && row < p.horizonRow { pixels[row * p.columns + column] = code }
        }

        if night {
            for (x, y) in stars { pixel(x, y, 0, 0, 2) }
            for dy in -4...4 {
                for dx in -4...4 where dx * dx + dy * dy <= 16 && (dx - 2) * (dx - 2) + (dy - 1) * (dy - 1) > 11 {
                    pixel(24, 9, dx, dy, 2)
                }
            }
        } else {
            for dy in -4...4 {
                for dx in -4...4 {
                    let distance = dx * dx + dy * dy
                    if distance <= 12 {
                        pixel(26, 11, dx, dy, 3)
                    } else if distance <= 20 && (dx + dy) % 2 == 0 {
                        pixel(26, 11, dx, dy, 2)
                    }
                }
            }
            for (x, y) in [(78, 8), (138, 10)] {
                for dx in -5...5 {
                    pixel(x, y, dx, 1, 1)
                    if (-3...3).contains(dx) { pixel(x, y, dx, 0, 2) }
                }
            }
        }
    }
}
