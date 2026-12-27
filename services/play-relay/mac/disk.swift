// Draws what is behind the icons in the disk image's window, for plain and Retina screens: swift disk.swift <file.tiff>
// Light, because Finder writes the icons' names in black over a picture.
import AppKit
let size = NSSize(width: 640, height: 400), ink = NSColor(srgbRed: 0.09, green: 0.10, blue: 0.13, alpha: 1)
func words(_ text: String, _ points: CGFloat, _ weight: NSFont.Weight, _ alpha: CGFloat, top: CGFloat) {
    let line = NSAttributedString(string: text, attributes: [.font: NSFont.systemFont(ofSize: points, weight: weight), .foregroundColor: ink.withAlphaComponent(alpha)])
    line.draw(at: NSPoint(x: (size.width - line.size().width) / 2, y: size.height - top - line.size().height))
}
let pictures = [1, 2].map { scale in
    let image = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: Int(size.width) * scale, pixelsHigh: Int(size.height) * scale, bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0)!
    image.size = size
    NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: image)
    NSGradient(starting: NSColor(srgbRed: 0.93, green: 0.935, blue: 0.95, alpha: 1), ending: NSColor(srgbRed: 0.985, green: 0.985, blue: 0.99, alpha: 1))!.draw(in: NSRect(origin: .zero, size: size), angle: 90)
    words("Arraste o Magikita para Aplicativos", 22, .semibold, 1, top: 48)
    words("Drag Magikita to Applications", 13, .regular, 0.6, top: 80)
    // The icons' centers are 220 from the top (disk.sh), at 170 and 470.
    let arrow = NSBezierPath(), y = size.height - 220; arrow.lineWidth = 2.5; arrow.lineCapStyle = .round; arrow.lineJoinStyle = .round
    arrow.move(to: NSPoint(x: 280, y: y)); arrow.line(to: NSPoint(x: 360, y: y))
    arrow.move(to: NSPoint(x: 349, y: y + 11)); arrow.line(to: NSPoint(x: 360, y: y)); arrow.line(to: NSPoint(x: 349, y: y - 11))
    ink.withAlphaComponent(0.45).setStroke()
    // One stroke, so that where the lines meet is not darker.
    arrow.stroke()
    NSGraphicsContext.current!.flushGraphics()
    return image
}
try! NSBitmapImageRep.representationOfImageReps(in: pictures, using: .tiff, properties: [.compressionMethod: NSBitmapImageRep.TIFFCompression.lzw.rawValue])!.write(to: URL(filePath: CommandLine.arguments[1]))
