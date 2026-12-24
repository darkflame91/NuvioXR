// Raw RGBA8 on stdin -> one .astc file on stdout, with macOS ImageIO. Usage: astc_encode <width> <height> <4|8>
// Only env_convert.py runs it (it builds it on first use); ImageIO knows 4x4 and 8x8 blocks.
#include <CoreGraphics/CoreGraphics.h>
#include <ImageIO/ImageIO.h>

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <vector>

int main(int argc, char** argv) {
    if (argc != 4) return 2;
    const size_t width = std::strtoul(argv[1], nullptr, 10), height = std::strtoul(argv[2], nullptr, 10);
    std::vector<uint8_t> rgba(width * height * 4);
    if (rgba.empty() || fread(rgba.data(), 1, rgba.size(), stdin) != rgba.size()) return 2;
    // ImageIO stores the bottom row first in ASTC files; texture uploads want the first row first.
    for (size_t y = 0; y < height / 2; ++y) {
        std::swap_ranges(&rgba[y * width * 4], &rgba[y * width * 4] + width * 4, &rgba[(height - 1 - y) * width * 4]);
    }
    CFDataRef pixels = CFDataCreate(nullptr, rgba.data(), static_cast<CFIndex>(rgba.size()));
    CGDataProviderRef provider = CGDataProviderCreateWithCFData(pixels);
    CGColorSpaceRef space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    CGImageRef image = CGImageCreate(width, height, 8, 32, width * 4, space, uint32_t(kCGImageAlphaLast), provider,
                                     nullptr, false, kCGRenderingIntentDefault);
    CFMutableDataRef out = CFDataCreateMutable(nullptr, 0);
    CGImageDestinationRef destination = CGImageDestinationCreateWithData(out, CFSTR("org.khronos.astc"), 1, nullptr);
    if (image == nullptr || destination == nullptr) return 1;
    const void* keys[] = {kCGImagePropertyASTCBlockSize, kCGImageDestinationLossyCompressionQuality};
    const float quality = 1.0f;
    CFNumberRef number = CFNumberCreate(nullptr, kCFNumberFloatType, &quality);
    const void* values[] = {argv[3][0] == '8' ? kCGImagePropertyASTCBlockSize8x8 : kCGImagePropertyASTCBlockSize4x4, number};
    CFDictionaryRef options = CFDictionaryCreate(nullptr, keys, values, 2, &kCFTypeDictionaryKeyCallBacks,
                                                 &kCFTypeDictionaryValueCallBacks);
    CGImageDestinationAddImage(destination, image, options);
    if (!CGImageDestinationFinalize(destination)) return 1;
    return fwrite(CFDataGetBytePtr(out), 1, static_cast<size_t>(CFDataGetLength(out)), stdout) ==
                           static_cast<size_t>(CFDataGetLength(out))
                   ? 0
                   : 1;
}
