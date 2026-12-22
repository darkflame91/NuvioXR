// make_dv_ipt.swift - HF10 test picture in Dolby Vision's IPT-PQ-c2 (10-bit full range), as HEVC or stereo MV-HEVC.
// Step 1 of 2; make_dv_ipt.py adds the RPUs and the Dolby Vision config. Needs macOS 14+ on Apple silicon.
//
// Usage: swiftc -O -o make_dv_ipt make_dv_ipt.swift && ./make_dv_ipt OUT.mov WIDTH HEIGHT SECONDS mono|stereo [mbps=25] [noise=0]
// Picture (BT.709, white = 100 nits): eight colour bars (white yellow cyan green magenta red blue black) over a grey ramp,
// noise: luma grain in 10-bit codes, changing with every frame, so the decoder gets a film-like load at the given bitrate.
// a moving white bar, and for stereo a square that is red in the left eye and green in the right one, shifted sideways.
import AVFoundation
import VideoToolbox

func fail(_ m: String) -> Never { FileHandle.standardError.write((m + "\n").data(using: .utf8)!); exit(1) }
let a = CommandLine.arguments
if a.count < 6 { fail("usage: make_dv_ipt OUT.mov WIDTH HEIGHT SECONDS mono|stereo [mbps]") }
let outURL = URL(fileURLWithPath: a[1]), W = Int(a[2])!, H = Int(a[3])!, frames = Int(Double(a[4])! * 24), stereo = a[5] == "stereo"
let mbps = a.count > 6 ? Double(a[6])! : 25, noise = a.count > 7 ? Int(a[7])! : 0
try? FileManager.default.removeItem(at: outURL)

// --- colour: BT.709 -> BT.2020 -> LMS -> L'M'S' (PQ) -> IPT -> stored code values (inverse of the RPU's curves)
typealias M3 = [Double]
func inv(_ m: M3) -> M3 {
    let d = m[0]*(m[4]*m[8]-m[5]*m[7]) - m[1]*(m[3]*m[8]-m[5]*m[6]) + m[2]*(m[3]*m[7]-m[4]*m[6])
    return [m[4]*m[8]-m[5]*m[7], m[2]*m[7]-m[1]*m[8], m[1]*m[5]-m[2]*m[4], m[5]*m[6]-m[3]*m[8], m[0]*m[8]-m[2]*m[6],
            m[2]*m[3]-m[0]*m[5], m[3]*m[7]-m[4]*m[6], m[1]*m[6]-m[0]*m[7], m[0]*m[4]-m[1]*m[3]].map { $0 / d }
}
func mul(_ m: M3, _ v: [Double]) -> [Double] { (0..<3).map { m[$0*3]*v[0] + m[$0*3+1]*v[1] + m[$0*3+2]*v[2] } }
func pq(_ y: Double) -> Double { let l = pow(max(y, 0), 0.1593017578125); return pow((0.8359375 + 18.8515625*l) / (1 + 18.6875*l), 78.84375) }
let from2020 = inv([1.660491, -0.587641, -0.072850, -0.124550, 1.132900, -0.008349, -0.018151, -0.100579, 1.118730])
let toLms = inv([3.06441879, -2.16597676, 0.10155818, -0.65612108, 1.78554118, -0.12943749, 0.01736321, -0.04725154, 1.03004253])
let uncross = inv([17081, -349, -349, -349, 17081, -349, -349, -349, 17081].map { $0 / 16384 })
let toIpt = inv([8192, 799, 1681, 8192, -933, 1091, 8192, 267, -5545].map { $0 / 8192 })
/// R'G'B' (gamma 2.4) to the 10-bit codes (I, P, T). The RPU undoes: v0 = 0.8 s + 0.2 s^2, v1 = v2 = 0.1 + 0.8 s.
func code(_ r: Double, _ g: Double, _ b: Double) -> (UInt16, UInt16, UInt16) {
    let lin = [r, g, b].map { pow($0, 2.4) * 100 / 10000 }
    let lms = mul(uncross, mul(toLms, mul(from2020, lin))).map(pq)
    let v = mul(toIpt, lms)
    let s0 = (-0.8 + (0.64 + 0.8 * v[0]).squareRoot()) / 0.4
    func q(_ x: Double) -> UInt16 { UInt16(max(0, min(1023, (x * 1023).rounded()))) << 6 }
    return (q(s0), q((v[1] + 0.5 - 0.1) / 0.8), q((v[2] + 0.5 - 0.1) / 0.8))
}

let bars: [(Double, Double, Double)] = [(1,1,1), (1,1,0), (0,1,1), (0,1,0), (1,0,1), (1,0,0), (0,0,1), (0,0,0)]
let barCodes = bars.map { code($0.0, $0.1, $0.2) }
let ramp = (0..<W).map { x in code(Double(x)/Double(W-1), Double(x)/Double(W-1), Double(x)/Double(W-1)) }
let white = code(1, 1, 1), red = code(0.8, 0, 0), green = code(0, 0.6, 0)
func pixel(_ x: Int, _ y: Int, _ eye: Int) -> (UInt16, UInt16, UInt16) {
    let side = H / 4, left = W / 2 - side / 2 + (stereo ? (eye == 0 ? 1 : -1) * W / 100 : 0)
    if stereo && x >= left && x < left + side && y >= H*3/8 && y < H*3/8 + side { return eye == 0 ? red : green }
    return y < H * 3 / 4 ? barCodes[min(7, x * 8 / W)] : ramp[x]
}

let writer = try AVAssetWriter(outputURL: outURL, fileType: .mov)
var compression: [String: Any] = [
    AVVideoAverageBitRateKey: Int(mbps * 1_000_000), AVVideoExpectedSourceFrameRateKey: 24, AVVideoMaxKeyFrameIntervalKey: 48,
    AVVideoProfileLevelKey: kVTProfileLevel_HEVC_Main10_AutoLevel as String,
]
if stereo {
    compression.merge([
        kVTCompressionPropertyKey_MVHEVCVideoLayerIDs as String: [0, 1], kVTCompressionPropertyKey_MVHEVCViewIDs as String: [0, 1],
        kVTCompressionPropertyKey_MVHEVCLeftAndRightViewIDs as String: [0, 1],
        kVTCompressionPropertyKey_HasLeftStereoEyeView as String: true, kVTCompressionPropertyKey_HasRightStereoEyeView as String: true,
    ]) { $1 }
}
let input = AVAssetWriterInput(mediaType: .video, outputSettings: [
    AVVideoCodecKey: AVVideoCodecType.hevc, AVVideoWidthKey: W, AVVideoHeightKey: H, AVVideoCompressionPropertiesKey: compression,
])
let format = kCVPixelFormatType_420YpCbCr10BiPlanarFullRange
let attributes: [String: Any] = [kCVPixelBufferPixelFormatTypeKey as String: format, kCVPixelBufferWidthKey as String: W,
                                 kCVPixelBufferHeightKey as String: H, kCVPixelBufferIOSurfacePropertiesKey as String: [:] as [String: Any]]
let stereoIn = stereo ? AVAssetWriterInputTaggedPixelBufferGroupAdaptor(assetWriterInput: input, sourcePixelBufferAttributes: attributes) : nil
let monoIn = stereo ? nil : AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: input, sourcePixelBufferAttributes: attributes)
writer.add(input)
guard writer.startWriting() else { fail("writer: \(String(describing: writer.error))") }
writer.startSession(atSourceTime: .zero)

// Static planes per eye, then only the moving bar is written per frame.
let barW = (W / 60) & ~1
func planes(_ eye: Int) -> ([UInt16], [UInt16]) {
    var y = [UInt16](repeating: 0, count: W * H), c = [UInt16](repeating: 0, count: W * H / 2)
    for j in 0..<H { for i in 0..<W {
        let p = pixel(i, j, eye)
        y[j*W+i] = p.0
        if i & 1 == 0 && j & 1 == 0 { c[j/2*W+i] = p.1; c[j/2*W+i+1] = p.2 }
    } }
    return (y, c)
}
let eyes = (0..<(stereo ? 2 : 1)).map(planes)
// Grain: seven noisy copies of each luma plane, shown in turn (more than the encoder's references look back).
func noisy(_ y: [UInt16]) -> [[UInt16]] {
    if noise == 0 { return [y] }
    return (0..<7).map { k in
        var out = y, seed = UInt32(k * 7919 + 1)
        let span = UInt32(2 * noise + 1)
        out.withUnsafeMutableBufferPointer { o in for i in 0..<o.count {
            seed = seed &* 1664525 &+ 1013904223
            o[i] = UInt16(max(0, min(65472, Int32(o[i]) + (Int32((seed >> 16) % span) - Int32(noise)) * 64)))
        } }
        return out
    }
}
let lumas = eyes.map { noisy($0.0) }
func buffer(_ eye: Int, _ n: Int) -> CVPixelBuffer {
    var pb: CVPixelBuffer?
    guard let pool = stereo ? stereoIn!.pixelBufferPool : monoIn!.pixelBufferPool,
          CVPixelBufferPoolCreatePixelBuffer(nil, pool, &pb) == kCVReturnSuccess, let b = pb else { fail("no pixel buffer") }
    CVBufferSetAttachment(b, kCVImageBufferColorPrimariesKey, kCVImageBufferColorPrimaries_ITU_R_2020, .shouldPropagate)
    CVBufferSetAttachment(b, kCVImageBufferTransferFunctionKey, kCVImageBufferTransferFunction_SMPTE_ST_2084_PQ, .shouldPropagate)
    CVBufferSetAttachment(b, kCVImageBufferYCbCrMatrixKey, kCVImageBufferYCbCrMatrix_ITU_R_2020, .shouldPropagate)
    CVPixelBufferLockBaseAddress(b, [])
    let x0 = (n * W / 120) % (W - barW) & ~1, top = H * 5 / 8, bottom = H * 11 / 16
    for (p, src) in [(0, lumas[eye][n % lumas[eye].count]), (1, eyes[eye].1)] {
        let base = CVPixelBufferGetBaseAddressOfPlane(b, p)!, stride = CVPixelBufferGetBytesPerRowOfPlane(b, p), rows = p == 0 ? H : H / 2
        src.withUnsafeBufferPointer { s in for j in 0..<rows {
            let row = (base + j * stride).assumingMemoryBound(to: UInt16.self)
            memcpy(row, s.baseAddress! + j * W, W * 2)
            let line = p == 0 ? j : j * 2
            if line >= top && line < bottom { for i in x0..<(x0 + barW) { row[i] = p == 0 ? white.0 : (i & 1 == 0 ? white.1 : white.2) } }
        } }
    }
    CVPixelBufferUnlockBaseAddress(b, [])
    return b
}
for n in 0..<frames {
    while !input.isReadyForMoreMediaData { usleep(1000) }
    let t = CMTime(value: CMTimeValue(n * 1000), timescale: 24000)
    let ok = stereo ? stereoIn!.appendTaggedBuffers([
        CMTaggedBuffer(tags: [.videoLayerID(0), .stereoView(.leftEye)], pixelBuffer: buffer(0, n)),
        CMTaggedBuffer(tags: [.videoLayerID(1), .stereoView(.rightEye)], pixelBuffer: buffer(1, n))], withPresentationTime: t)
        : monoIn!.append(buffer(0, n), withPresentationTime: t)
    if !ok { fail("append \(n): \(String(describing: writer.error))") }
}
input.markAsFinished()
let sem = DispatchSemaphore(value: 0)
writer.finishWriting { sem.signal() }
sem.wait()
if writer.status != .completed { fail("finish: \(String(describing: writer.error))") }
print("wrote \(frames) \(stereo ? "stereo " : "")frames \(W)x\(H)")
