#include <SDL.h>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <algorithm>
#include <cmath>
#include <iterator>
#include <memory>
#include <vector>

extern "C" {
#include <libavutil/frame.h>
#include <libavutil/hwcontext.h>
}

namespace {
struct Probe {
    int width = 0;
    int height = 0;
    std::vector<SDL_Point> points;
    unsigned int phase = 0;
    unsigned int matches = 0;
    Uint64 nextSample = 0;

    explicit Probe(const QByteArray& data)
    {
        const auto config = QJsonDocument::fromJson(data).object();
        width = config.value("width").toInt();
        height = config.value("height").toInt();
        const int x = config.value("x").toInt();
        const int y = config.value("y").toInt();
        const auto markers = config.value("points").toArray();
        const bool singleSource = config.value("singleSource").toBool();
        if (width <= 0 || width > 8192 || height <= 0 || height > 8192 ||
            (singleSource ? markers.size() != 1 : markers.size() < 2 || markers.size() > 8)) return;
        for (const auto& marker : markers) {
            const auto coordinates = marker.toObject();
            const qint64 px = qint64(coordinates.value("x").toInt()) - x;
            const qint64 py = qint64(coordinates.value("y").toInt()) - y;
            if (px < 0 || px >= width || py < 0 || py >= height) {
                points.clear();
                return;
            }
            points.push_back({static_cast<int>(px), static_cast<int>(py)});
        }
    }
};

struct FreeFrame {
    void operator()(AVFrame* frame) const { av_frame_free(&frame); }
};
}

// Verification build only. Read the synthetic marker luma from the live decoded frame without saving video.
void sampleWorkbenchPrivacyFrame(const AVFrame* decoded)
{
    static Probe probe(qgetenv("JRC_WORKBENCH_VERIFY_PRIVACY"));
    constexpr int minimum[] = {194, 82, 143};
    constexpr int maximum[] = {245, 114, 180};
    constexpr const char* messages[] = {
        "JavaRemote privacy sample: initial marker reached the decoder on every screen",
        "JavaRemote privacy sample: new backing pixels reached the decoder through the local covers",
        "JavaRemote privacy sample: restored marker reached the decoder on every screen",
    };
    constexpr const char* sourceMessages[] = {
        "JavaRemote single display marker reached the decoder",
        "JavaRemote single display marker changed during capture",
        "JavaRemote single display marker completed",
    };
    const Uint64 now = SDL_GetTicks64();
    if (probe.points.empty() || probe.phase >= std::size(messages) || now < probe.nextSample) return;
    probe.nextSample = now + 200;

    std::unique_ptr<AVFrame, FreeFrame> software;
    const AVFrame* frame = decoded;
    if (frame->hw_frames_ctx) {
        software.reset(av_frame_alloc());
        if (!software || av_hwframe_transfer_data(software.get(), frame, 0) < 0) return;
        frame = software.get();
    }
    if ((frame->format != AV_PIX_FMT_NV12 && frame->format != AV_PIX_FMT_YUV420P && frame->format != AV_PIX_FMT_YUVJ420P) ||
        !frame->data[0] || frame->width <= 0 || frame->height <= 0 || frame->linesize[0] < frame->width) return;

    const double scale = std::min(double(frame->width) / probe.width, double(frame->height) / probe.height);
    const bool matches = std::all_of(probe.points.begin(), probe.points.end(), [&](SDL_Point marker) {
        const auto x = std::lround((frame->width - probe.width * scale) / 2 + marker.x * scale);
        const auto y = std::lround((frame->height - probe.height * scale) / 2 + marker.y * scale);
        if (x < 0 || x >= frame->width || y < 0 || y >= frame->height) return false;
        const int luma = frame->data[0][y * frame->linesize[0] + x];
        return luma >= minimum[probe.phase] && luma <= maximum[probe.phase];
    });
    probe.matches = matches ? probe.matches + 1 : 0;
    if (probe.matches == 2) {
        const auto& observed = probe.points.size() == 1 ? sourceMessages : messages;
        SDL_LogInfo(SDL_LOG_CATEGORY_APPLICATION, "%s", observed[probe.phase++]);
        probe.matches = 0;
    }
}
