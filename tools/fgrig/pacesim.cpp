// Orion FG pacing simulator: drives app/src/main/cpp/orion/renderer/fg_pacing.hpp (the code the renderer runs) in virtual time against a model of
// the game, the GPU and the display, and scores what the player would see: frames a second, how much of the game's own speed the generation
// costs, how even the motion is (judder) and how often a frame is held, repeated or late.
//
// Model (all times in seconds, internally ms where the names say so):
//   game      renders a frame every max(cpu, gpu) where gpu = its own GPU time + what generation takes from the same GPU for the last pair
//   engine    a pair costs flowMs + count * finalMs on the GPU, a shown frame costs presentMs (the GL pass); the guard sees the pair's average
//   renderer  one thread, as in egl.cpp: handles the newest real frame, sleeps until each frame is due, presents it, drops the rest of a
//             pair when two newer real frames have come
//   display   shows a frame at the first vsync at or after its time, one frame per vsync (a second frame for the same vsync waits for the next)
//
//   pacesim --grid                       the standard matrix, one line each, problems marked
//   pacesim --refresh 120 --fps 40 --mode 0 --mult 4 --flow 2 --final 1.5 --present 0.8 --gpu 18 [--jitter 0.1] [--hitch 0.01] [--secs 40] [--trace]
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <random>
#include <string>
#include <vector>

#include "../../app/src/main/cpp/orion/renderer/fg_pacing.hpp"

struct Config {
    double refresh = 120;
    double gameFps = 40;           // what the game does alone
    double gpuShare = 0.9;         // how much of its frame time the game spends on the GPU (1: GPU bound, then generation costs it frames)
    int mode = 0, mult = 4, target = 0;
    int startTier = 0;             // the GPU's starting tier (fgpace::startTier)
    double flowMs = 2.0, finalMs = 1.5, presentMs = 0.8;
    double jitter = 0.0;           // relative sigma of the game's frame time
    double hitch = 0.0;            // chance of a stall on a frame
    double hitchMs = 60;
    double secs = 40;
    double dropAt = 0, dropFactor = 1;   // the game itself gets slower by this factor from this time (a new scene)
    unsigned seed = 7;
    bool trace = false;
};

struct Shown {
    double slot;       // the vsync it appeared on
    double content;    // the point of the game's time it shows
    double due;        // when it was meant to appear
    bool real;
};

struct Result {
    double gameFpsAlone = 0, gameFps = 0, shownFps = 0, meanRatio = 0, loss = 0;
    double judderRms = 0, judderMax = 0;     // |content speed - 1| between consecutive shown frames
    double gapP99 = 0, gapMax = 0;           // seconds between shown frames
    int late = 0, repeats = 0, drops = 0, holds = 0, pairs = 0, cutPairs = 0;
    double capEnd = 0;
    int tierEnd = 0;
    double latencyMs = 0;                    // how long after the game finished a frame its content appears
};

static Result simulate(const Config &c) {
    std::mt19937 rng(c.seed);
    std::normal_distribution<double> noise(0.0, 1.0);
    std::uniform_real_distribution<double> uni(0.0, 1.0);
    const double baseFrame = 1.0 / c.gameFps;
    double gameClock = 0, extraGpu = 0;
    auto frameTime = [&](double extraGpuSeconds) {
        // never faster than the game's own pace; generation's GPU time lands on the share of the frame the GPU is busy with
        const double natural = baseFrame * ((c.dropAt > 0 && gameClock >= c.dropAt) ? c.dropFactor : 1.0);
        double t = std::max(natural, natural * c.gpuShare + extraGpuSeconds);
        if (c.jitter > 0) t *= std::max(0.5, 1.0 + c.jitter * noise(rng));
        if (c.hitch > 0 && uni(rng) < c.hitch) t += c.hitchMs / 1000.0;
        return t;
    };

    fgpace::Settings settings{c.mode, c.mult, c.target};
    fgpace::CostGuard guard;
    guard.seed(c.startTier);
    fgpace::Cadence cadence;

    // the game's real frames, made as the simulation goes (their pace depends on what generation takes)
    struct Real { double t; };
    std::vector<Real> reals;
    auto makeReal = [&]() { gameClock += frameTime(extraGpu); reals.push_back({gameClock}); };
    makeReal();

    std::vector<Shown> shown;
    double rt = 0;                       // the renderer thread's time
    size_t processed = 0;                // reals handled (index of the newest one the renderer has taken)
    double lastRealTime = 0, lastGap = 0;
    double intervals[8] = {0};
    int intervalCount = 0;
    size_t counted = 0;                  // reals whose arrival was already folded into the intervals
    double fgPhase = 0, fgRatio = 0;
    bool havePair = false;
    int hitches = 0;
    double sumRatio = 0;
    long ratioN = 0;
    double secondStart = 0;
    int shownThisSecond = 0;
    Result res;
    double lastSlot = -1;
    const double vs = 1.0 / c.refresh;
    double lastMeasured[4] = {0, 0, 0, 0};   // the GPU time each output took the last time it was used (what the renderer knows)
    double prevRealT = 0;                // the real frame before the newest, for the content time of a generated frame

    auto present = [&](double at, double content, bool isReal, double due) {
        double slot = std::ceil(at * c.refresh - 1e-9) / c.refresh;
        if (lastSlot >= 0 && slot <= lastSlot + 1e-9) {
            slot = lastSlot + vs;
            res.repeats++;                // two frames wanted the same vsync: the later waits
        }
        lastSlot = slot;
        shown.push_back({slot, content, due, isReal});
        shownThisSecond++;
        return slot;
    };
    auto note = [&](const fgpace::CostGuard::Event &e) { (void) e; };

    while (true) {
        // the next real frame the renderer takes: the newest arrived by the time it is free (or the next to arrive)
        while (reals.back().t <= rt && reals.back().t < c.secs) makeReal();
        if (reals.size() <= processed + 1 && reals.back().t <= rt) break;
        size_t newest = reals.size() - 1;
        while (newest > processed && reals[newest].t > std::max(rt, reals[processed + 1].t)) newest--;
        if (newest <= processed) newest = processed + 1;
        if (newest >= reals.size()) { makeReal(); newest = reals.size() - 1; }
        const double arrive = reals[newest].t;
        if (arrive >= c.secs) break;
        rt = std::max(rt, arrive);
        // arrivals up to now feed the interval estimate (egl.cpp markContentUpdate)
        for (; counted < reals.size() && reals[counted].t <= rt; ++counted) {
            double gapHere = lastRealTime > 0 ? reals[counted].t - lastRealTime : 0;
            lastGap = gapHere;
            if (lastRealTime > 0) intervals[intervalCount++ % 8] = gapHere;
            lastRealTime = reals[counted].t;
        }
        // keep the game going while the renderer works: generate later reals as time passes (done lazily above)
        double interval = 0;
        if (intervalCount >= 8) {
            double sum = 0, lo = intervals[0], hi = intervals[0];
            for (double v : intervals) { sum += v; lo = std::min(lo, v); hi = std::max(hi, v); }
            interval = (sum - lo - hi) / 6.0;
        }
        const double gap = lastGap;
        if (guard.retry(interval, rt).kind == fgpace::CostGuard::Event::Cleared) {}
        const double ratio = fgpace::ratioFor(interval, c.refresh, settings, guard.cap.load(), fgRatio > 0, fgRatio > 0 ? guard.reference(interval) : 0);
        const double tNew = reals[newest].t, tPrev = processed < newest ? reals[newest - 1].t : prevRealT;
        prevRealT = tPrev;
        const bool wasPair = havePair;
        if (ratio == 0) {
            if (fgRatio > 0 || havePair) { havePair = false; fgPhase = 0; res.cutPairs++; }
            fgRatio = 0;
            guard.idle(interval);
            present(rt, tNew, true, rt);
            extraGpu = 0;
            processed = newest;
            rt += 0.0005;
            continue;
        }
        if (fgRatio == 0) guard.begin(interval);
        fgRatio = ratio;
        sumRatio += ratio; ratioN++;
        const bool hitch = interval > 0 && gap > interval * 1.75 && gap > interval + 0.015;
        if (hitch) hitches++;
        havePair = true;
        if (!wasPair || hitch) {
            present(rt, tNew, true, rt);
            fgPhase = 0;
            cadence.reset();
            processed = newest;
            rt += 0.0005;
            continue;
        }
        res.pairs++;
        const fgpace::Plan plan = fgpace::planPhases(fgPhase, ratio, 4);
        const double step = interval / ratio;
        const double submitted = rt;
        const double tf = fgpace::CostGuard::kTierCost[guard.tier.load()];
        const double flow = tf * c.flowMs * (1.0 + 0.03 * noise(rng)), fin = tf * c.finalMs * (1.0 + 0.03 * noise(rng));
        double trueMs[4], knownMs[4], cumKnown[4], acc = 0, avgKnown = 0;
        for (int k = 0; k < plan.count; ++k) {
            trueMs[k] = (k == 0 ? flow + fin : fin);
            knownMs[k] = lastMeasured[k] > 0 ? lastMeasured[k] : trueMs[k];
            acc += knownMs[k];
            cumKnown[k] = acc;
            avgKnown += knownMs[k] / plan.count;
        }
        const double perFrame = plan.count > 0 ? avgKnown : fin;
        if (plan.count > 0) {
            auto e = guard.pair(ratio, interval, float(perFrame), submitted);
            (void) e; note(e);
        }
        bool overtaken = false;
        for (int k = 0; k < plan.count; ++k) {
            while (reals.back().t <= rt && reals.back().t < c.secs) makeReal();    // the game goes on while the renderer sleeps
            size_t arrivedNow = 0;
            for (auto &r : reals) if (r.t <= rt) arrivedNow++;
            if (k > 0 && arrivedNow - 1 - newest >= 2) { res.drops += plan.count - k; overtaken = true; break; }
            double at = cadence.due(k, submitted, cumKnown[k], rt, step);
            double trueCum = 0;
            for (int i = 0; i <= k; ++i) trueCum += trueMs[i];
            const double ready = submitted + trueCum / 1000.0 + 0.002;   // when the GPU really has it
            const double want = at;
            at = std::max(at, ready);
            if (at > want + 0.0005) res.late++;
            rt = std::max(rt, at - 0.002);
            const double content = tPrev + plan.phases[k] * (tNew - tPrev);
            present(at, content, false, want);
            cadence.shown(step);
            rt = std::max(rt, at);
        }
        if (overtaken) { fgPhase = plan.r; processed = newest; continue; }
        if (plan.end <= 1.0 + 0.05) {
            double at = cadence.due(-1, submitted, 0, rt, step);
            rt = std::max(rt, at - 0.002);
            present(at, tNew, true, at);
            cadence.shown(step);
            rt = std::max(rt, at);
            fgPhase = plan.end + plan.r - 1.0;
        } else {
            fgPhase = plan.end - 1.0;
            res.holds++;
        }
        for (int k = 0; k < plan.count; ++k) lastMeasured[k] = trueMs[k];
        extraGpu = ((flow + plan.count * fin) + (plan.count + 1) * c.presentMs - c.presentMs) / 1000.0;
        processed = newest;
        if (rt - secondStart >= 1.0) {
            const double shownFps = shownThisSecond / (rt - secondStart);
            auto e = guard.second(ratio, interval > 0 ? 1.0 / interval : 0, shownFps, hitches > 0, rt);
            (void) e; note(e);
            if (interval > 0) { auto l = guard.loss(ratio, interval, rt); (void) l; }
            hitches = 0; shownThisSecond = 0; secondStart = rt;
            if (c.trace)
                printf("t=%6.2f game %5.1f shown %5.1f ratio %.2f cap %.2f tier %d cost %.2f\n", rt, interval > 0 ? 1.0 / interval : 0, shownFps, ratio, guard.cap.load(), guard.tier.load(), guard.costAverage());
        }
    }

    // score the steady part (after a warm-up of a quarter, at most 8 s)
    const double warm = std::min(8.0, c.secs * 0.25);
    std::vector<Shown> s;
    for (auto &f : shown) if (f.slot >= warm && f.slot <= c.secs) s.push_back(f);
    if (s.size() < 10) return res;
    const double span = s.back().slot - s.front().slot;
    res.shownFps = (s.size() - 1) / span;
    std::vector<double> gaps, jud;
    long reals_n = 0;
    for (size_t i = 1; i < s.size(); ++i) {
        gaps.push_back(s[i].slot - s[i - 1].slot);
        double dt = s[i].slot - s[i - 1].slot;
        if (dt > 0) jud.push_back(std::fabs((s[i].content - s[i - 1].content) / dt - 1.0));
        if (s[i].real) reals_n++;
    }
    { long made = 0; for (auto &r : reals) if (r.t >= warm && r.t <= c.secs) made++; res.gameFps = made / (c.secs - warm); }
    (void) reals_n;
    std::sort(gaps.begin(), gaps.end());
    res.gapP99 = gaps[size_t(gaps.size() * 0.99)];
    res.gapMax = gaps.back();
    double sq = 0;
    for (double j : jud) { sq += j * j; res.judderMax = std::max(res.judderMax, j); }
    res.judderRms = std::sqrt(sq / jud.size());
    res.meanRatio = ratioN ? sumRatio / ratioN : 0;
    res.gameFpsAlone = c.gameFps;
    res.loss = 100.0 * (1.0 - res.gameFps / c.gameFps);
    res.capEnd = guard.cap.load();
    res.tierEnd = guard.tier.load();
    double lat = 0;
    for (auto &f : s) if (!f.real) lat += 0;
    (void) lat;
    return res;
}

static const char *modeName(const Config &c, char *buf) {
    if (c.mode == 2) snprintf(buf, 16, "t%d", c.target);
    else if (c.mode == 1) snprintf(buf, 16, "x%d", c.mult);
    else snprintf(buf, 16, "auto%d", c.mult);
    return buf;
}

static void line(const Config &c, const Result &r, const char *tag) {
    char m[16];
    modeName(c, m);
    // the shown rate asked for: the game's, times the ratio the setting wants, within the display
    double asked = std::min(c.refresh, c.mode == 2 ? std::min<double>(c.target, 4.0 * c.gameFps) : std::min(c.refresh, c.gameFps * (c.mode == 1 ? c.mult : c.mult)));
    std::string flags;
    if (r.shownFps < 0.9 * asked && r.capEnd == 0) flags += " UNDER";
    if (r.judderRms > 0.35) flags += " JUDDER";
    if (r.gapP99 > 2.6 / c.refresh && r.gapP99 > 2.2 * (1.0 / std::max(1.0, r.shownFps))) flags += " STALL";
    if (r.loss > 12) flags += " GAME-LOSS";
    printf("%-6s %4.0fHz game %5.1f %-6s cost %4.1f+%4.1f | shown %6.1f (x%.2f) gameNow %5.1f loss %5.1f%% | judder rms %.2f max %.2f | gap p99 %5.1f ms max %5.1f | late %3d rep %3d drop %3d cap %.2f tier %d%s\n",
           tag, c.refresh, c.gameFps, m, c.flowMs, c.finalMs, r.shownFps, r.meanRatio, r.gameFps, r.loss, r.judderRms, r.judderMax,
           r.gapP99 * 1000, r.gapMax * 1000, r.late, r.repeats, r.drops, r.capEnd, r.tierEnd, flags.c_str());
}

int main(int argc, char **argv) {
    Config c;
    bool grid = false;
    for (int i = 1; i < argc; ++i) {
        std::string a = argv[i];
        auto next = [&]() { return i + 1 < argc ? atof(argv[++i]) : 0.0; };
        if (a == "--grid") grid = true;
        else if (a == "--refresh") c.refresh = next();
        else if (a == "--fps") c.gameFps = next();
        else if (a == "--mode") c.mode = int(next());
        else if (a == "--mult") c.mult = int(next());
        else if (a == "--target") c.target = int(next());
        else if (a == "--flow") c.flowMs = next();
        else if (a == "--final") c.finalMs = next();
        else if (a == "--present") c.presentMs = next();
        else if (a == "--gpu") c.gpuShare = next();
        else if (a == "--jitter") c.jitter = next();
        else if (a == "--hitch") c.hitch = next();
        else if (a == "--secs") c.secs = next();
        else if (a == "--seed") c.seed = unsigned(next());
        else if (a == "--trace") c.trace = true;
        else if (a == "--dropat") c.dropAt = next();
        else if (a == "--dropby") c.dropFactor = next();
        else if (a == "--gpuname") { if (i + 1 < argc) c.startTier = fgpace::startTier(argv[++i]); }
        else if (a == "--start") c.startTier = int(next());
    }
    if (!grid) { line(c, simulate(c), "run"); return 0; }

    struct Cost { const char *name; double flow, fin, pres; };
    // measured or modelled cost of a pair and of a shown frame, on the phones (ms): see docs/framegen/PACING.md
    const Cost costs[] = {{"light", 1.2, 0.9, 0.5}, {"mid", 2.4, 1.8, 0.8}, {"heavy", 4.5, 3.4, 1.2}};
    int bad = 0, total = 0;
    for (const Cost &k : costs)
        for (double refresh : {60.0, 90.0, 120.0})
            for (double fps : {24.0, 30.0, 40.0, 45.0, 60.0}) {
                if (fps > refresh) continue;
                struct M { int mode, mult, target; } modes[] = {{0, 4, 0}, {0, 2, 0}, {1, 2, 0}, {1, 3, 0}, {1, 4, 0}, {2, 4, 60}, {2, 4, 90}, {2, 4, 120}};
                for (auto &m : modes) {
                    Config g = c;
                    g.refresh = refresh; g.gameFps = fps; g.mode = m.mode; g.mult = m.mult; g.target = m.target;
                    g.flowMs = k.flow; g.finalMs = k.fin; g.presentMs = k.pres; g.jitter = 0.06; g.hitch = 0.004;
                    Result r = simulate(g);
                    total++;
                    char buf[512];
                    (void) buf;
                    line(g, r, k.name);
                }
            }
    printf("%d runs\n", total);
    (void) bad;
    return 0;
}
