// Draws the app's icon from the site's (app/icon.svg) in every size macOS asks for: swift icon.swift <svg> <folder.iconset>
import AppKit
let svg = NSImage(contentsOfFile: CommandLine.arguments[1])!, folder = URL(filePath: CommandLine.arguments[2])
try! FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
for size in [16, 32, 128, 256, 512] { for scale in [1, 2] {
    let side = size * scale, margin = Double(side) * 0.098
    let image = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: side, pixelsHigh: side, bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0)!
    NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: image)
    svg.draw(in: NSRect(x: 0, y: 0, width: side, height: side).insetBy(dx: margin, dy: margin))
    NSGraphicsContext.current!.flushGraphics()
    try! image.representation(using: .png, properties: [:])!.write(to: folder.appending(path: "icon_\(size)x\(size)\(scale == 2 ? "@2x" : "").png"))
} }
