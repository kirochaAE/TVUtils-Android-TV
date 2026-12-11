import AppKit

guard CommandLine.arguments.count == 3,
      let icon = NSImage(contentsOfFile: CommandLine.arguments[1]) else {
    fatalError("Usage: swift render_home_banner.swift INPUT_ICON OUTPUT_BANNER")
}

func color(_ red: Int, _ green: Int, _ blue: Int) -> NSColor {
    NSColor(
        srgbRed: CGFloat(red) / 255,
        green: CGFloat(green) / 255,
        blue: CGFloat(blue) / 255,
        alpha: 1
    )
}

let size = NSSize(width: 320, height: 180)
let canvas = NSRect(origin: .zero, size: size)
guard let bitmap = NSBitmapImageRep(
    bitmapDataPlanes: nil,
    pixelsWide: 320,
    pixelsHigh: 180,
    bitsPerSample: 8,
    samplesPerPixel: 4,
    hasAlpha: true,
    isPlanar: false,
    colorSpaceName: .deviceRGB,
    bytesPerRow: 0,
    bitsPerPixel: 0
), let context = NSGraphicsContext(bitmapImageRep: bitmap),
   let background = NSGradient(starting: color(15, 16, 35), ending: color(25, 37, 67)) else {
    fatalError("Could not create Android TV banner")
}

NSGraphicsContext.saveGraphicsState()
NSGraphicsContext.current = context
context.imageInterpolation = .high
background.draw(in: canvas, angle: 25)

let iconRect = NSRect(x: 23, y: 40, width: 100, height: 100)
let iconMask = NSBezierPath(roundedRect: iconRect, xRadius: 21, yRadius: 21)
NSGraphicsContext.saveGraphicsState()
iconMask.addClip()
icon.draw(in: iconRect, from: .zero, operation: .sourceOver, fraction: 1)
NSGraphicsContext.restoreGraphicsState()
color(74, 92, 131).setStroke()
iconMask.lineWidth = 1
iconMask.stroke()

("TVUtils" as NSString).draw(at: NSPoint(x: 145, y: 83), withAttributes: [
    .font: NSFont.systemFont(ofSize: 38, weight: .bold),
    .foregroundColor: color(243, 246, 255),
])
("Home" as NSString).draw(at: NSPoint(x: 147, y: 54), withAttributes: [
    .font: NSFont.systemFont(ofSize: 24, weight: .semibold),
    .foregroundColor: color(101, 240, 218),
])

NSGraphicsContext.restoreGraphicsState()
guard let png = bitmap.representation(using: .png, properties: [:]) else {
    fatalError("Could not encode Android TV banner")
}
try png.write(to: URL(fileURLWithPath: CommandLine.arguments[2]), options: .atomic)
