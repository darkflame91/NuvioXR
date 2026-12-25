// P3.6: a slow, careful stereo matcher on the CPU (semi-global matching, census cost, both directions checked). It is the judge:
// it measures the parallax of real films, and of what the headset's shaders (depth_range.cpp) make of them. It shares no code
// and no method with those shaders.
#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <thread>
#include <vector>

struct Gray {
    int w = 0, h = 0;
    std::vector<float> v;
    float at(int x, int y) const { return v[size_t(std::clamp(y, 0, h - 1)) * w + std::clamp(x, 0, w - 1)]; }
};

// Box-reduced luma of the w0 columns from x0 of an RGBA picture (row 0 first), w x h.
inline Gray Reduce(const uint8_t* rgba, int stride, int x0, int w0, int h0, int w, int h) {
    Gray g;
    g.w = w;
    g.h = h;
    g.v.resize(size_t(w) * h);
    for (int y = 0; y < h; ++y) {
        const int ya = y * h0 / h, yb = std::max(ya + 1, (y + 1) * h0 / h);
        for (int x = 0; x < w; ++x) {
            const int xa = x * w0 / w, xb = std::max(xa + 1, (x + 1) * w0 / w);
            float sum = 0;
            for (int yy = ya; yy < yb; ++yy) {
                for (int xx = xa; xx < xb; ++xx) {
                    const uint8_t* p = rgba + (size_t(yy) * stride + x0 + xx) * 4;
                    sum += 0.299f * p[0] + 0.587f * p[1] + 0.114f * p[2];
                }
            }
            g.v[size_t(y) * w + x] = sum / float((yb - ya) * (xb - xa));
        }
    }
    return g;
}

// Parallax per pixel of the left picture, in its pixels: x in the right picture = x + d. NAN = no trusted match.
struct Parallax {
    int w = 0, h = 0;
    std::vector<float> left, right;  // on the left picture's grid / on the right one's
};

class StereoMeasure {
public:
    // Searched: dMin .. dMax pixels.
    static Parallax Run(const Gray& l, const Gray& r, int dMin, int dMax) {
        const int w = l.w, h = l.h, n = dMax - dMin + 1;
        const std::vector<uint64_t> cl = Census(l), cr = Census(r);
        std::vector<uint8_t> cost(size_t(w) * h * n);
        Rows(h, [&](int y) {
            for (int x = 0; x < w; ++x) {
                for (int k = 0; k < n; ++k) {
                    const int xr = x + dMin + k;
                    cost[(size_t(y) * w + x) * n + k] =
                            xr < 0 || xr >= w ? 40 : uint8_t(__builtin_popcountll(cl[size_t(y) * w + x] ^ cr[size_t(y) * w + xr]));
                }
            }
        });
        std::vector<uint16_t> sum(size_t(w) * h * n, 0);
        const int dirs[8][2] = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {-1, -1}, {1, -1}, {-1, 1}};
        std::vector<std::vector<uint16_t>> part(4);
        std::vector<std::thread> threads;
        for (int t = 0; t < 4; ++t) {
            threads.emplace_back([&, t] {
                part[t].assign(sum.size(), 0);
                for (int i = 0; i < 2; ++i) Path(l, cost, n, dirs[t * 2 + i][0], dirs[t * 2 + i][1], part[t]);
            });
        }
        for (auto& t : threads) t.join();
        for (const auto& p : part) {
            for (size_t i = 0; i < sum.size(); ++i) sum[i] = uint16_t(sum[i] + p[i]);
        }
        Parallax out;
        out.w = w;
        out.h = h;
        std::vector<float> dl(size_t(w) * h, NAN), dr(size_t(w) * h, NAN);
        Rows(h, [&](int y) {
            for (int x = 0; x < w; ++x) {
                const uint16_t* s = &sum[(size_t(y) * w + x) * n];
                dl[size_t(y) * w + x] = Best(n, [&](int k) { return int(s[k]); }) + dMin;
                dr[size_t(y) * w + x] = Best(n, [&](int k) {
                    const int xl = x - (dMin + k);
                    return xl < 0 || xl >= w ? 1 << 20 : int(sum[(size_t(y) * w + xl) * n + k]);
                }) + dMin;
            }
        });
        out.left = Checked(dl, dr, w, h, 1, l);
        out.right = Checked(dr, dl, w, h, -1, r);
        return out;
    }

private:
    template <class F>
    static void Rows(int h, F f) {
        std::vector<std::thread> threads;
        const int n = 8;
        for (int t = 0; t < n; ++t) {
            threads.emplace_back([&, t] {
                for (int y = h * t / n; y < h * (t + 1) / n; ++y) f(y);
            });
        }
        for (auto& t : threads) t.join();
    }
    static std::vector<uint64_t> Census(const Gray& g) {
        std::vector<uint64_t> out(size_t(g.w) * g.h);
        Rows(g.h, [&](int y) {
            for (int x = 0; x < g.w; ++x) {
                const float c = g.at(x, y);
                uint64_t bits = 0;
                for (int j = -3; j <= 3; ++j) {
                    for (int i = -4; i <= 4; ++i) {
                        if (i != 0 || j != 0) bits = bits << 1 | (g.at(x + i, y + j) < c - 0.5f ? 1 : 0);
                    }
                }
                out[size_t(y) * g.w + x] = bits;
            }
        });
        return out;
    }
    static void Path(const Gray& g, const std::vector<uint8_t>& cost, int n, int dx, int dy, std::vector<uint16_t>& sum) {
        const int w = g.w, h = g.h, p1 = 6;
        std::vector<uint16_t> now(size_t(w) * n), before(size_t(w) * n), row(size_t(w) * n);
        const bool horizontal = dy == 0;
        for (int yi = 0; yi < h; ++yi) {
            const int y = dy < 0 ? h - 1 - yi : yi;
            for (int xi = 0; xi < w; ++xi) {
                const int x = dx < 0 ? w - 1 - xi : xi;
                const uint8_t* c = &cost[(size_t(y) * w + x) * n];
                uint16_t* o = &now[size_t(x) * n];
                const int px = x - dx, py = y - dy;
                if (px < 0 || px >= w || py < 0 || py >= h) {
                    for (int k = 0; k < n; ++k) o[k] = c[k];
                } else {
                    const uint16_t* p = horizontal ? &now[size_t(px) * n] : &before[size_t(px) * n];
                    int least = p[0];
                    for (int k = 1; k < n; ++k) least = std::min<int>(least, p[k]);
                    const float step = std::fabs(g.at(x, y) - g.at(px, py));
                    const int p2 = std::max(p1 + 4, int(90 / (1 + step / 6)));
                    for (int k = 0; k < n; ++k) {
                        int b = std::min<int>(p[k], least + p2);
                        if (k > 0) b = std::min(b, p[k - 1] + p1);
                        if (k + 1 < n) b = std::min(b, p[k + 1] + p1);
                        o[k] = uint16_t(c[k] + b - least);
                    }
                }
                uint16_t* s = &sum[(size_t(y) * w + x) * n];
                for (int k = 0; k < n; ++k) s[k] = uint16_t(s[k] + o[k]);
            }
            if (!horizontal) std::swap(now, before);
        }
    }
    template <class F>
    static float Best(int n, F f) {
        int k = 0, least = 1 << 30;
        for (int i = 0; i < n; ++i) {
            const int v = f(i);
            if (v < least) least = v, k = i;
        }
        int second = 1 << 30;
        for (int i = 0; i < n; ++i) {
            if (std::abs(i - k) > 2) second = std::min(second, f(i));
        }
        if (k == 0 || k == n - 1 || least >= 1 << 20 || second < least * 1.04f + 8) return NAN;  // not clearly the best
        const float a = float(f(k - 1)), b = float(least), c = float(f(k + 1));
        const float den = a - 2 * b + c;
        return k + (den > 0 && c < 1 << 19 && a < 1 << 19 ? std::clamp((a - c) / (2 * den), -0.5f, 0.5f) : 0.0f);
    }
    static std::vector<float> Checked(const std::vector<float>& a, const std::vector<float>& b, int w, int h, int sign, const Gray& g) {
        std::vector<float> out(a.size(), NAN);
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                const float d = a[size_t(y) * w + x];
                if (std::isnan(d)) continue;
                const int o = int(std::lround(x + sign * d));
                if (o < 0 || o >= w) continue;
                const float e = b[size_t(y) * w + o];
                // Nothing to see here (flat): the smoothness chose the value, not the picture.
                float lo = 1e9f, hi = -1e9f;
                for (int i = -4; i <= 4; ++i) lo = std::min(lo, g.at(x + i, y)), hi = std::max(hi, g.at(x + i, y));
                if (!std::isnan(e) && std::fabs(d - e) <= 1.0f && hi - lo > 4) out[size_t(y) * w + x] = d;
            }
        }
        return out;
    }
};

inline float Percentile(std::vector<float>& v, float p) {
    if (v.empty()) return NAN;
    const size_t i = std::min(v.size() - 1, size_t(p * v.size()));
    std::nth_element(v.begin(), v.begin() + i, v.end());
    return v[i];
}
