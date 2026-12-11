// make_mvhevc.swift - encodes a stereo MV-HEVC .mov (layer 0 = left eye / hero, layer 1 = right eye) from a
// full side-by-side (FSBS, left eye on the left) source, using AVFoundation + VideoToolbox (macOS 14+, Apple silicon).
//
// Usage:  swiftc -O -o make_mvhevc make_mvhevc.swift && ./make_mvhevc IN_FSBS.(mkv|mp4|mov) OUT.mov [bitrateMbps=8] [maxSeconds]
//   (or:  swift make_mvhevc.swift IN OUT)
// Input must be readable by AVFoundation (mp4/mov/m4v; run make_test_media.sh which emits an .mp4 FSBS copy for this).
// Writes: MV-HEVC video only, view IDs 0/1, hero eye left, baseline 63.5 mm, horizontal FOV 90 deg, disparity adj 0.
import AVFoundation
import CoreImage
import CoreMedia
import VideoToolbox

func fail(_ m: String) -> Never { FileHandle.standardError.write((m + "\n").data(using: .utf8)!); exit(1) }

let args = CommandLine.arguments
if args.count < 3 { fail("usage: make_mvhevc IN_FSBS OUT.mov [bitrateMbps] [maxSeconds]") }
let inURL = URL(fileURLWithPath: args[1]), outURL = URL(fileURLWithPath: args[2])
let mbps = args.count > 3 ? Double(args[3]) ?? 8 : 8
let maxSeconds = args.count > 4 ? Double(args[4]) ?? 0 : 0
try? FileManager.default.removeItem(at: outURL)

let asset = AVURLAsset(url: inURL)
guard let track = asset.tracks(withMediaType: .video).first else { fail("no video track in input") }
let full = track.naturalSize
let eyeW = Int(full.width) / 2, eyeH = Int(full.height)
print("input \(Int(full.width))x\(Int(full.height)) -> per-eye \(eyeW)x\(eyeH)")

let reader = try AVAssetReader(asset: asset)
let readerOut = AVAssetReaderTrackOutput(track: track, outputSettings: [
    kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
    kCVPixelBufferIOSurfacePropertiesKey as String: [:],
])
reader.add(readerOut)

let writer = try AVAssetWriter(outputURL: outURL, fileType: .mov)
let compression: [String: Any] = [
    kVTCompressionPropertyKey_MVHEVCVideoLayerIDs as String: [0, 1],
    kVTCompressionPropertyKey_MVHEVCViewIDs as String: [0, 1],
    kVTCompressionPropertyKey_MVHEVCLeftAndRightViewIDs as String: [0, 1],
    kVTCompressionPropertyKey_HasLeftStereoEyeView as String: true,
    kVTCompressionPropertyKey_HasRightStereoEyeView as String: true,
    kVTCompressionPropertyKey_HeroEye as String: kCMFormatDescriptionHeroEye_Left,
    kVTCompressionPropertyKey_StereoCameraBaseline as String: 63500,       // micrometres
    kVTCompressionPropertyKey_HorizontalDisparityAdjustment as String: 0,  // 1/10000 of image width
    kVTCompressionPropertyKey_HorizontalFieldOfView as String: 90000,      // millidegrees
    AVVideoAverageBitRateKey: Int(mbps * 1_000_000),
    AVVideoExpectedSourceFrameRateKey: 30,
    AVVideoMaxKeyFrameIntervalKey: 30,
]
let input = AVAssetWriterInput(mediaType: .video, outputSettings: [
    AVVideoCodecKey: AVVideoCodecType.hevc,
    AVVideoWidthKey: eyeW, AVVideoHeightKey: eyeH,
    AVVideoCompressionPropertiesKey: compression,
])
let adaptor = AVAssetWriterInputTaggedPixelBufferGroupAdaptor(assetWriterInput: input, sourcePixelBufferAttributes: [
    kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
    kCVPixelBufferWidthKey as String: eyeW, kCVPixelBufferHeightKey as String: eyeH,
])
guard writer.canAdd(input) else { fail("writer cannot add MV-HEVC input") }
writer.add(input)
guard reader.startReading() else { fail("reader: \(String(describing: reader.error))") }
guard writer.startWriting() else { fail("writer: \(String(describing: writer.error))") }
writer.startSession(atSourceTime: .zero)

let ci = CIContext()
func makeBuffer() -> CVPixelBuffer {
    var pb: CVPixelBuffer?
    guard let pool = adaptor.pixelBufferPool,
          CVPixelBufferPoolCreatePixelBuffer(nil, pool, &pb) == kCVReturnSuccess, let b = pb else { fail("no pixel buffer from pool") }
    return b
}
func crop(_ src: CVPixelBuffer, x: Int) -> CVPixelBuffer {
    let dst = makeBuffer()
    let img = CIImage(cvPixelBuffer: src).cropped(to: CGRect(x: x, y: 0, width: eyeW, height: eyeH))
        .transformed(by: CGAffineTransform(translationX: CGFloat(-x), y: 0))
    ci.render(img, to: dst)
    return dst
}

var n = 0
var first: CMTime?
while let sample = readerOut.copyNextSampleBuffer() {
    guard let pix = CMSampleBufferGetImageBuffer(sample) else { continue }
    let pts = CMSampleBufferGetPresentationTimeStamp(sample)
    if first == nil { first = pts }
    let t = CMTimeSubtract(pts, first!)
    if maxSeconds > 0 && CMTimeGetSeconds(t) >= maxSeconds { break }
    let l = CMTaggedBuffer(tags: [.videoLayerID(0), .stereoView(.leftEye)], pixelBuffer: crop(pix, x: 0))
    let r = CMTaggedBuffer(tags: [.videoLayerID(1), .stereoView(.rightEye)], pixelBuffer: crop(pix, x: eyeW))
    while !input.isReadyForMoreMediaData { usleep(2000) }
    if !adaptor.appendTaggedBuffers([l, r], withPresentationTime: t) { fail("append failed at frame \(n): \(String(describing: writer.error))") }
    n += 1
}
input.markAsFinished()
let sem = DispatchSemaphore(value: 0)
writer.finishWriting { sem.signal() }
sem.wait()
if writer.status != .completed { fail("finish failed: \(String(describing: writer.error))") }
print("wrote \(n) stereo frames -> \(outURL.path)")
