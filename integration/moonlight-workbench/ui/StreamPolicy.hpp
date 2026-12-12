#pragma once

#include <QJsonArray>
#include <QJsonObject>
#include <QStringList>
#include <QRect>
#include <QSize>
#include <algorithm>
#include <cmath>
#include "../../moonlight-ipad/JavaRemoteStreamRate.inc"

// The host captures a physical bounding rectangle. Preserve the relative offsets of its
// tiles, including negative desktop origins and gaps, through negotiation and cropping.
namespace StreamPolicy {
struct DisplayLayout {
    QRect bounds;
    QStringList ids;
    QList<QRect> tiles;
    bool valid() const { return !tiles.isEmpty(); }
};

// Validate the whole report before changing a live screen selection. Ignoring
// individual invalid tiles could remap input onto a different physical display.
inline DisplayLayout displayLayout(const QJsonArray& screens) {
    if (screens.isEmpty() || screens.size() > 8) return {};
    DisplayLayout layout;
    for (const auto& entry : screens) {
        const auto row = entry.toObject();
        const auto id = row.value("id").toString();
        const int x = row.value("x").toInt(100000), y = row.value("y").toInt(100000);
        const int w = row.value("width").toInt(), h = row.value("height").toInt();
        if (id.isEmpty() || layout.ids.contains(id) || x < -32768 || x > 32767 || y < -32768 || y > 32767 ||
            w < 1 || w > 8192 || h < 1 || h > 8192) return {};
        const QRect tile(x,y,w,h);
        for (const auto& previous : layout.tiles) if (previous.intersects(tile)) return {};
        layout.tiles.append(tile);
        layout.bounds = layout.bounds.united(tile);
        layout.ids.append(id);
    }
    if (layout.bounds.width() > 8192 || layout.bounds.height() > 8192 ||
        qint64(layout.bounds.width()) * layout.bounds.height() > 16777216) return {};
    return layout;
}

inline QSize raster(const QJsonArray& screens, QSize perScreen) {
    if (screens.size() < 2 || perScreen.isEmpty()) return perScreen;
    const auto layout = displayLayout(screens);
    if (!layout.valid()) return perScreen;
    const auto bounds = layout.bounds;
    double scale = 0;
    for (const auto& tile : layout.tiles) {
        const auto fit = std::min(double(perScreen.width()) / std::max(tile.width(),tile.height()),
                                  double(perScreen.height()) / std::min(tile.width(),tile.height()));
        scale = std::max(scale, std::min(1., fit));
    }
    auto even = [scale](int pixels) { return 2 * int(std::ceil(pixels * scale / 2)); };
    return {even(bounds.width()), even(bounds.height())};
}

// A screen selector is an opaque uint64 encoded as decimal. Never convert it
// to a QML number. A partial, ambiguous or legacy list only permits the atlas.
inline QStringList screenKeys(const QJsonArray& screens) {
    if (screens.size() < 2 || !displayLayout(screens).valid()) return {};
    QStringList keys;
    for (const auto& row : screens) {
        const auto key = row.toObject().value("screenKey").toString();
        bool ok = false;
        const quint64 number = key.toULongLong(&ok);
        if (!ok || !number || key != QString::number(number) || keys.contains(key)) return {};
        keys.append(key);
    }
    return keys;
}

struct View {
    QSize size;
    QString key;
    bool selectable;
};
inline View plan(const QJsonArray& screens, QSize requested, const QString& choice = {}) {
    const auto keys = screenKeys(screens);
    const int index = choice.isEmpty() ? 0 : int(keys.indexOf(choice));
    if (keys.isEmpty() || choice == QStringLiteral("all") || index < 0 || requested.isEmpty()) {
        return {raster(screens, requested), {}, !keys.isEmpty() && choice == QStringLiteral("all")};
    }
    const auto tile = displayLayout(screens).tiles.at(index);
    const double fit = std::min({1., double(requested.width()) / std::max(tile.width(),tile.height()),
                                     double(requested.height()) / std::min(tile.width(),tile.height())});
    const auto even = [fit](int value) { return 2 * int(std::ceil(fit * value * .5)); };
    return {{even(tile.width()), even(tile.height())}, keys.at(index), true};
}

// One observation per completed network frame-loss interval (3 seconds). Never infer
// loss from low FPS on a static desktop, or count the same sample twice.
class AdaptiveRate {
public:
    explicit AdaptiveRate(quint32 previousReport = 0) : state(JRInitialRate(true)) {
        state.lastReport = previousReport;
    }
    int sample(quint64 now, quint32 report, int rtt, int jitter) {
        const int previous = state.target;
        JRSampleRate(&state, double(now) / 1000.0, report, rtt, jitter);
        return state.target != previous ? state.target : 0;
    }
    int ratio() const { return state.target; }
private:
    JRStreamRate state;
};

// The host accepts a fraction of the original stream budget. The limit includes
// any multi-display scaling done at negotiation, while manual kbps is always total.
class LiveRate {
public:
    explicit LiveRate(bool automatic) : adapting(automatic) {}
    static int minimum(int limit) {
        return limit > 0 ? std::min(limit, std::max(1000, (limit + 4) / 5)) : 0;
    }
    static int request(int limit, int kbps, bool automatic) {
        if (limit <= 0 || kbps <= 0) return 0;
        if (automatic) return Automatic;
        if (kbps < minimum(limit) || kbps > limit) return 0;
        return int((qint64(kbps) * 1000 + limit / 2) / limit);
    }
    // Keep only the newest choice during the host's 3 s cooldown. Allow a little
    // timing slack and periodically refresh, since the encoder has no control ACK.
    int update(quint64 now, int request, quint32 report, int rtt, int jitter) {
        if (request == Automatic && !adapting) {
            adaptive = AdaptiveRate(report); // don't act on loss from manual mode
            adapting = true;
        } else if (request >= 200 && request <= 1000) {
            adapting = false;
            fixed = request;
        }
        if (adapting) adaptive.sample(now, report, rtt, jitter);
        if (sent && now - sentAt < 3250) return 0;
        return ratio() != lastSent || (sent && now - sentAt >= 15000) ? ratio() : 0;
    }
    void markSent(quint64 now) {
        sent = true;
        sentAt = now;
        lastSent = ratio();
    }
    bool automatic() const { return adapting; }
    int ratio() const { return adapting ? adaptive.ratio() : fixed; }
private:
    static constexpr int Automatic = -1;
    AdaptiveRate adaptive;
    bool adapting, sent = false;
    int fixed = 1000, lastSent = 1000;
    quint64 sentAt = 0;
};
}
