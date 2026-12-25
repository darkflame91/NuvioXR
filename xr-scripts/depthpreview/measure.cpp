// P3.6: parallax of real 3D films. Reads full side-by-side RGBA pictures from stdin:
//   ffmpeg -i film.mkv -f rawvideo -pix_fmt rgba - | measure WIDTH HEIGHT NAME [DUMP_PREFIX]
// (WIDTH = both eyes). Prints one line per picture and one for the film; percent of one eye's width, + = behind the screen.
#include <cstdio>
#include <string>

#include "stereo_measure.h"

int main(int argc, char** argv) {
    if (argc < 4) return fputs("usage: measure WIDTH HEIGHT NAME < rgba\n", stderr), 1;
    const int W = atoi(argv[1]), H = atoi(argv[2]);
    const int w = 960, h = 960 * H / (W / 2);
    std::vector<uint8_t> px(size_t(W) * H * 4);
    std::vector<float> all, lows, mids, highs;
    int n = 0;
    while (fread(px.data(), 1, px.size(), stdin) == px.size()) {
        const Gray l = Reduce(px.data(), W, 0, W / 2, H, w, h), r = Reduce(px.data(), W, W / 2, W / 2, H, w, h);
        const Parallax p = StereoMeasure::Run(l, r, -80, 60);
        std::vector<float> v;
        for (float d : p.left) if (!std::isnan(d)) v.push_back(d / w * 100);
        const float known = v.size() / float(w * h);
        ++n;
        if (known < 0.08f) { printf("%s %d known %.2f\n", argv[3], n, known); continue; }
        const float a = Percentile(v, 0.02f), b = Percentile(v, 0.5f), c = Percentile(v, 0.98f);
        printf("%s %d known %.2f p2 %.2f p50 %.2f p98 %.2f\n", argv[3], n, known, a, b, c);
        lows.push_back(a), mids.push_back(b), highs.push_back(c);
        for (size_t i = 0; i < v.size(); i += 7) all.push_back(v[i]);
        if (argc > 4) {
            FILE* f = fopen((std::string(argv[4]) + "_" + std::to_string(n) + ".pgm").c_str(), "wb");
            fprintf(f, "P5 %d %d 255\n", w, h);
            for (float d : p.left) fputc(std::isnan(d) ? 0 : std::clamp(int(128 - d / w * 100 * 40), 1, 255), f);
            fclose(f);
        }
    }
    printf("FILM %s pictures %zu | all p2 %.2f p50 %.2f p98 %.2f | per picture, median: p2 %.2f p50 %.2f p98 %.2f, deepest p98 %.2f, nearest p2 %.2f\n",
           argv[3], lows.size(), Percentile(all, .02f), Percentile(all, .5f), Percentile(all, .98f), Percentile(lows, .5f),
           Percentile(mids, .5f), Percentile(highs, .5f), Percentile(highs, .95f), Percentile(lows, .05f));
}
