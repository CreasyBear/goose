import CoreGraphics
import Foundation
import GooseAppState
import ImageIO

/// An Android-style ARGB_8888 pixel buffer (`0xAARRGGBB` per `Int`), straight alpha, row-major. The twin atlas
/// (`goose_twin_atlas.png`, decoded by the host) and every CPU raster the twin and pond bake use this layout, so the
/// Kotlin pixel maths ports with no channel shuffling.
struct ArgbPixels: Equatable, Sendable {
    let width: Int
    let height: Int
    var pixels: [UInt32]

    init(width: Int, height: Int, pixels: [UInt32]) {
        let (count, overflow) = width.multipliedReportingOverflow(by: height)
        let valid = width > 0 && height > 0 && !overflow && pixels.count >= count
        self.width = valid ? width : 0
        self.height = valid ? height : 0
        self.pixels = valid ? pixels : []
    }

    subscript(x: Int, y: Int) -> UInt32 {
        guard x >= 0, x < width, y >= 0, y < height else { return 0 }
        let index = y * width + x
        return index < pixels.count ? pixels[index] : 0
    }

    /// `atlas.readPixels(startX, startY, width, height)`; `nil` when the rect leaves the buffer.
    func crop(x: Int, y: Int, width w: Int, height h: Int) -> ArgbPixels? {
        guard x >= 0, y >= 0, w > 0, h > 0, w <= width, h <= height, x <= width - w, y <= height - h else { return nil }
        var out = [UInt32](repeating: 0, count: w * h)
        for row in 0..<h {
            for col in 0..<w { out[row * w + col] = pixels[(y + row) * width + x + col] }
        }
        return ArgbPixels(width: w, height: h, pixels: out)
    }
}

enum GooseRaster {
    /// `OPAQUE_SILHOUETTE_PIXEL` (GooseTwinDialAperture.kt:147): opaque white, tinted at draw time.
    static let opaqueSilhouette: UInt32 = .max

    /// `dilateAlphaMask4Neighbor` (GooseTwinDialAperture.kt:515): a `(w + 2) x (h + 2)` mask, `rim` on every pixel
    /// within Manhattan distance 1 of an opaque source pixel, transparent elsewhere.
    static func dilateAlphaMask4Neighbor(_ src: ArgbPixels, rim: UInt32 = opaqueSilhouette) -> ArgbPixels {
        guard src.width > 0, src.height > 0 else { return src }
        let outW = src.width + 2, outH = src.height + 2
        var out = [UInt32](repeating: 0, count: outW * outH)
        for y in 0..<src.height {
            for x in 0..<src.width where src[x, y] >> 24 != 0 {
                let ox = x + 1, oy = y + 1
                for (dx, dy) in [(0, 0), (-1, 0), (1, 0), (0, -1), (0, 1)] { out[(oy + dy) * outW + ox + dx] = rim }
            }
        }
        return ArgbPixels(width: outW, height: outH, pixels: out)
    }

    /// `buildOrthonormalBasisColorMatrix` + `preTintSingleAtlas`, on the CPU once: the atlas stores each pixel as
    /// one of transparent / R / G / B, and the tint maps R, G and B to three palette colours, keeping alpha.
    static func preTint(_ src: ArgbPixels, r: RGBA8, g: RGBA8, b: RGBA8) -> ArgbPixels {
        let basis = [r, g, b].map { SIMD3<Float>(Float($0.red), Float($0.green), Float($0.blue)) / 255 }
        var out = src
        for i in 0..<(src.width * src.height) {
            let p = src.pixels[i]
            let a = p >> 24
            if a == 0 { out.pixels[i] = 0; continue }
            let rgb = SIMD3<Float>(Float((p >> 16) & 0xFF), Float((p >> 8) & 0xFF), Float(p & 0xFF)) / 255
            let mixed = basis[0] * rgb.x + basis[1] * rgb.y + basis[2] * rgb.z
            out.pixels[i] = (a << 24) | (channel(mixed.x) << 16) | (channel(mixed.y) << 8) | channel(mixed.z)
        }
        return out
    }

    /// `lerp(a, b, t)` of two opaque palette colours, as an ARGB pixel (Compose `lerp(Color, Color, Float)`).
    static func lerpArgb(_ a: RGBA8, _ b: RGBA8, _ t: Float) -> UInt32 {
        func mix(_ x: UInt8, _ y: UInt8) -> UInt32 { channel((Float(x) + (Float(y) - Float(x)) * t) / 255) }
        return (mix(a.alpha, b.alpha) << 24) | (mix(a.red, b.red) << 16) | (mix(a.green, b.green) << 8) | mix(a.blue, b.blue)
    }

    /// A straight-alpha ARGB buffer as a premultiplied `CGImage` (what `Bitmap.createBitmap(pixels, ...)` makes).
    /// `nil` only if CoreGraphics refuses the buffer.
    static func makeImage(_ src: ArgbPixels) -> CGImage? {
        guard src.width > 0, src.height > 0, src.width * src.height <= src.pixels.count else { return nil }
        var bytes = [UInt8](repeating: 0, count: src.width * src.height * 4)
        for i in 0..<(src.width * src.height) {
            let p = src.pixels[i]
            let a = p >> 24
            // Premultiply with rounding, so an opaque pixel keeps its exact bytes.
            func pre(_ c: UInt32) -> UInt8 { UInt8((c * a + 127) / 255) }
            bytes[i * 4] = pre((p >> 16) & 0xFF)
            bytes[i * 4 + 1] = pre((p >> 8) & 0xFF)
            bytes[i * 4 + 2] = pre(p & 0xFF)
            bytes[i * 4 + 3] = UInt8(a)
        }
        guard let space = CGColorSpace(name: CGColorSpace.sRGB),
              let provider = CGDataProvider(data: Data(bytes) as CFData) else { return nil }
        return CGImage(width: src.width, height: src.height, bitsPerComponent: 8, bitsPerPixel: 32, bytesPerRow: src.width * 4,
                       space: space, bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.premultipliedLast.rawValue),
                       provider: provider, decode: nil, shouldInterpolate: false, intent: .defaultIntent)
    }

    private static func channel(_ unit: Float) -> UInt32 { UInt32(min(max((unit * 255).rounded(), 0), 255)) }

    // MARK: Atlas PNG

    /// The bundled atlases (`GooseiOS/Resources/Twin`, byte-identical to Android `drawable-nodpi`).
    enum BundledAtlas: String, Sendable, CaseIterable {
        case twin = "goose_twin_atlas"
        case pondTiles = "goose_pond_tiles"
    }

    /// Decodes a pixel-art atlas PNG into straight-alpha ARGB, as Android's `ImageBitmap.imageResource` hands it to
    /// `readPixels`: no colour management (the decoded bytes are read as stored), no filtering, and premultiplied
    /// rows divided back out with rounding. Synchronous and `Sendable`-clean, so call it off the main actor
    /// (`loadBundledAtlas` does). `nil` if the file is missing or is not an 8-bit RGB(A) image.
    static func loadAtlasPng(url: URL) -> ArgbPixels? {
        let options = [kCGImageSourceShouldCache: false] as CFDictionary
        guard let source = CGImageSourceCreateWithURL(url as CFURL, options),
              let image = CGImageSourceCreateImageAtIndex(source, 0, options) else { return nil }
        return argbPixels(image)
    }

    /// `loadAtlasPng` for a bundled atlas, decoded on a detached task so a caller on the main actor never blocks.
    static func loadBundledAtlas(_ atlas: BundledAtlas = .twin, bundle: Bundle = .main) async -> ArgbPixels? {
        guard let url = bundle.url(forResource: atlas.rawValue, withExtension: "png", subdirectory: "Twin")
            ?? bundle.url(forResource: atlas.rawValue, withExtension: "png") else { return nil }
        return await Task.detached(priority: .userInitiated) { loadAtlasPng(url: url) }.value
    }

    /// The raw stored bytes of an 8-bit RGB(A) `CGImage` as ARGB: channel order from the alpha and byte-order bits,
    /// premultiplication undone. ImageIO expands the atlases' 2-bit palette PNGs to sRGB RGBA8 premultiplied-last.
    static func argbPixels(_ image: CGImage) -> ArgbPixels? {
        let w = image.width, h = image.height
        guard w > 0, h > 0, image.bitsPerComponent == 8, image.colorSpace?.model == .rgb,
              image.bitsPerPixel == 32 || image.bitsPerPixel == 24,
              let data = image.dataProvider?.data, let base = CFDataGetBytePtr(data) else { return nil }
        let bpp = image.bitsPerPixel / 8, rowBytes = image.bytesPerRow
        guard rowBytes >= w * bpp, CFDataGetLength(data) >= rowBytes * (h - 1) + w * bpp else { return nil }
        let alpha = image.alphaInfo
        let order = image.bitmapInfo.intersection(.byteOrderMask)
        // Memory order of the four (or three) bytes, before any little-endian swap.
        let reversed = bpp == 4 && (order == .byteOrder32Little)
        let alphaFirst = alpha == .first || alpha == .premultipliedFirst || alpha == .noneSkipFirst
        let hasAlpha = alpha == .first || alpha == .last || alpha == .premultipliedFirst || alpha == .premultipliedLast
        let premultiplied = alpha == .premultipliedFirst || alpha == .premultipliedLast
        var out = [UInt32](repeating: 0, count: w * h)
        for y in 0..<h {
            for x in 0..<w {
                let o = y * rowBytes + x * bpp
                var b0 = UInt32(base[o]), b1 = UInt32(base[o + 1]), b2 = UInt32(base[o + 2])
                var b3 = bpp == 4 ? UInt32(base[o + 3]) : 0
                if reversed { swap(&b0, &b3); swap(&b1, &b2) }
                var a: UInt32 = 255, r: UInt32, g: UInt32, b: UInt32
                if bpp == 3 {
                    (r, g, b) = (b0, b1, b2)
                } else if alphaFirst {
                    (r, g, b) = (b1, b2, b3)
                    if hasAlpha { a = b0 }
                } else {
                    (r, g, b) = (b0, b1, b2)
                    if hasAlpha { a = b3 }
                }
                if a == 0 { continue }
                if premultiplied && a < 255 {
                    func un(_ c: UInt32) -> UInt32 { min((c * 255 + a / 2) / a, 255) }
                    (r, g, b) = (un(r), un(g), un(b))
                }
                out[y * w + x] = (a << 24) | (r << 16) | (g << 8) | b
            }
        }
        return ArgbPixels(width: w, height: h, pixels: out)
    }
}
