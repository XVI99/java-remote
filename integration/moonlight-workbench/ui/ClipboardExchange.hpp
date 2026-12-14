#pragma once

#include <QJsonObject>
#include "jrc_clipboard.hpp"
#include <QThread>
#include <QUuid>
#include <QElapsedTimer>
#include <atomic>
#include "../../moonlight-ipad/JavaRemoteTransferPacing.h"

// Runs on the clipboard worker. The control session and both Win32 sequence
// numbers are compare-and-swap guards, including at the last chunk.
namespace ClipboardExchange {
using namespace jrc::clip;
static_assert(JRClipChunk == chunk_size, "clipboard wire chunk mismatch");
struct Result {
    status state = status::busy;
    DWORD local = 0;
    QString remote;
};

inline bool revision(const QString& value) {
    bool valid = false;
    const auto number = value.toUInt(&valid);
    return valid && value == QString::number(number);
}

template<class Post, class Current, class Read, class Write>
Result exchange(const QString& scope,const QString& remote,DWORD local,bool sending,
                Post post,Current current,Read readLocal,Write writeLocal,
                const std::atomic_uint* spacing = nullptr) {
    Result result {status::busy,local,remote};
    if (!scope.toULongLong() || !revision(remote)) return result;
    const auto valid = [&] {
        return !QThread::currentThread()->isInterruptionRequested() && current() == local;
    };
    if (!valid()) return result;
    QJsonObject body {{"scope",scope},{"revision",remote},
                      {"id",QUuid::createUuid().toString(QUuid::Id128)}};
    const auto rejected = [&](const QJsonObject& reply) {
        if (reply.value("ok").toBool()) return false;
        const auto reason = reply.value("reason").toString();
        if (reason == QStringLiteral("changed")) result.state = status::changed;
        else if (reason == QStringLiteral("invalid")) result.state = status::invalid;
        return true;
    };
    bytes data;
    quint64 offset = 0;
    // Pace the *start* of each subsequent request. Network time already
    // spent on a chunk counts towards the interval. Never hold the UI, delay
    // a one-chunk copy/commit, or send another chunk after revocation.
    QElapsedTimer previous;
    const auto ready = [&] {
        if (!valid()) return false;
        if (spacing && previous.isValid()) {
            for (;;) {
                const qint64 remaining = qint64(spacing->load(std::memory_order_relaxed)) - previous.elapsed();
                if (remaining <= 0) break;
                QThread::msleep(static_cast<unsigned long>(std::min<qint64>(remaining, 30)));
                if (!valid()) return false;
            }
        }
        previous.start();
        return true;
    };
    if (sending) {
        const auto state = readLocal(local,data);
        if (state != status::ok) { result.state = state; return result; }
        if (data.empty()) return result;
        body.insert("op",QStringLiteral("push"));
        body.insert("total",QString::number(data.size()));
        while (offset < data.size()) {
            if (!ready()) return result;
            const auto size = std::min<std::size_t>(chunk_size,data.size()-offset);
            const auto part = QByteArray::fromRawData(reinterpret_cast<const char*>(data.data()+offset),qsizetype(size));
            body.insert("offset",QString::number(offset));
            body.insert("data",QString::fromLatin1(part.toHex()));
            const auto reply = post(body);
            offset += size;
            if (rejected(reply) || reply.value("offset").toString() != QString::number(offset)) return result;
        }
        if (!valid()) return result;
        body.remove("data");
        body.insert("op",QStringLiteral("commit"));
        body.insert("offset",QString::number(offset));
        const auto reply = post(body);
        if (rejected(reply)) return result;
        const auto actual = reply.value("revision").toString();
        if (revision(actual)) {
            result.remote = actual;
            result.state = status::ok;
        }
        return result;
    }

    body.insert("op",QStringLiteral("pull"));
    quint64 total = 0;
    do {
        if (!ready()) return result;
        body.insert("offset",QString::number(offset));
        const auto reply = post(body);
        if (rejected(reply)) return result;
        if (!offset && reply.value("omitted").toBool()) {
            result.state = status::omitted;
            return result;
        }
        bool parsed = false;
        const auto length = reply.value("total").toString().toULongLong(&parsed);
        if (!parsed || length <= offset || (offset && length != total) ||
            reply.value("offset").toString() != QString::number(offset) ||
            reply.value("revision").toString() != remote) return result;
        if (!offset && !room(length)) { result.state = status::memory; return result; }
        total = length;
        const auto encoded = reply.value("data").toString().toLatin1();
        if (quint64(encoded.size()) != 2 * std::min<quint64>(chunk_size,total-offset)) return result;
        const auto part = QByteArray::fromHex(encoded);
        if (part.toHex() != encoded) return result;
        data.insert(data.end(),part.begin(),part.end());
        offset += quint64(part.size());
    } while (offset < total);
    if (valid()) result.state = writeLocal(data,local,result.local,valid);
    return result;
}
}
