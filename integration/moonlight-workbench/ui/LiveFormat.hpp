#pragma once

#include "StreamPolicy.hpp"
#include <QElapsedTimer>
#include <QVariantMap>

// UI thread only. Serial numbers are kept as strings on the wire (including
// QML/JS), and a reply from an earlier session can never commit preferences.
class LiveFormat {
public:
    struct Choice {
        int height = 0, fps = 0;
        QSize raster;
        int autoKbps = 0;
        explicit operator bool() const { return height != 0; }
    };

    bool pending() const { return bool(queued) || bool(sent); }
    QVariantMap status() const {
        const auto choice = queued ? queued : sent;
        return {{"supported", !epoch.isEmpty()}, {"pending",pending()}, {"epoch",epoch},
                {"height",choice.height}, {"fps",choice.fps}, {"message",message},
                {"actualFps",actualFps},{"budgetKbps",budgetKbps}};
    }

    bool queue(int height, int fps, const QJsonArray& displays, const QString& screen, int autoKbps=0) {
        if (epoch.isEmpty() || (height != 720 && height != 1080 && height != 1440) ||
            (fps != 30 && fps != 60 && fps != 90 && fps != 144)) return false;
        if (!screen.isEmpty() && !StreamPolicy::screenKeys(displays).contains(screen)) return false;
        const QSize requested(height*16/9,height);
        const auto view = StreamPolicy::plan(displays,requested,
            screen.isEmpty() ? QStringLiteral("all") : screen);
        if (autoKbps < 0 || autoKbps > 200000 || view.size.isEmpty()) return false;
        const double scale = double(view.size.width())*view.size.height()/(requested.width()*requested.height());
        const int budget = autoKbps ? qBound(2000,qRound(autoKbps*qMax(1.,scale)),100000) : 0;
        queued = {height, fps, view.size, budget};
        if (!sent) elapsed.start();
        message = QStringLiteral("正在切换画面…");
        return true;
    }

    QJsonObject take() {
        if (!queued || sent || (lastSend.isValid() && lastSend.elapsed() < 380)) return {};
        sent = queued;
        queued = {};
        expected = serial + 1;
        elapsed.start();
        lastSend.start();
        QJsonObject body {{"epoch",epoch},{"serial",QString::number(serial)},{"width",sent.raster.width()},
                          {"height",sent.raster.height()},{"fps",sent.fps}};
        if (sent.autoKbps) body.insert("autoKbps",sent.autoKbps);
        return body;
    }

    void failed() {
        sent = {};
        if (!queued) message = QStringLiteral("切换未获确认，请重试");
        else elapsed.start();
    }

    bool expire() {
        if (!pending() || elapsed.elapsed() < 8500) return false;
        queued = {};
        failed();
        return true;
    }

    Choice observe(const QJsonObject& report) {
        const auto id = report.value("epoch").toString();
        const auto number = report.value("serial").toString();
        bool valid = false;
        const auto revision = number.toULongLong(&valid);
        const int w = report.value("width").toInt(), h = report.value("height").toInt();
        const int fps = report.value("fps").toInt();
        if (!valid || number != QString::number(revision) || id.toULongLong() == 0 ||
            w < 1 || w > 8192 || h < 1 || h > 8192 || fps < 1 || fps > 240 ||
            !report.value("pending").isBool() || !report.value("rejected").isBool()) return {};
        if (epoch != id) {
            *this = {};
            epoch = id;
        }
        if (revision < serial) return {};
        serial = revision;
        actualFps = fps;
        const int budget = report.value("budgetKbps").toInt();
        if (budget >= 2000 && budget <= 100000) budgetKbps = budget;
        if (!sent || revision < expected || report.value("pending").toBool()) return {};
        const auto completed = sent;
        sent = {};
        if (queued) elapsed.start();
        if (revision != expected || report.value("rejected").toBool() ||
            completed.raster != QSize(w,h) || completed.fps != fps) {
            if (!queued) message = QStringLiteral("对端未能切换，已保留原画质");
            return {};
        }
        if (!queued) message = QStringLiteral("已切换至 %1 × %2 · %3 FPS").arg(w).arg(h).arg(fps);
        return completed;
    }

private:
    QString epoch, message;
    quint64 serial = 0, expected = 0;
    int actualFps = 0, budgetKbps = 0;
    Choice sent, queued;
    QElapsedTimer lastSend, elapsed;
};
