#pragma once

#include "backend/computermanager.h"
#include "backend/nvcomputer.h"
#include "backend/nvhttp.h"
#include "PairedDesktopClient.hpp"
#include <QGuiApplication>
#include <QJsonDocument>
#include <QJsonObject>
#include <QJsonArray>
#include <QPointer>
#include <QThread>
#include <QTimer>
#include <QUrlQuery>
#include <QWindow>
#include <limits>
#include <memory>
#include <algorithm>
#include <cstring>
#include <stdexcept>
#include <chrono>
#ifdef JRC_WORKBENCH_VERIFICATION
#include <QFile>
#endif
#ifdef Q_OS_WIN
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#endif

class PeerServices : public QObject {
    Q_OBJECT
    Q_PROPERTY(QVariantList displays READ displays NOTIFY changed)
    Q_PROPERTY(QString clipboardStatus READ clipboardStatus NOTIFY changed)
    Q_PROPERTY(QVariantMap privacy READ privacy NOTIFY changed)
public:
    explicit PeerServices(QObject* parent = nullptr) : QObject(parent) {
        poll.setInterval(750);
        connect(&poll,&QTimer::timeout,this,&PeerServices::fetch);
    }
    ~PeerServices() override {
        stop();
        if (worker) worker->wait();
    }
    QVariantList displays() const { return monitors; }
    QString clipboardStatus() const { return message; }
    QVariantMap privacy()const{return privacyState;}
    Q_INVOKABLE bool start(ComputerManager* manager, const QString& id) {
        stop();
        if (!manager) return false;
        for (auto* candidate : manager->getComputers()) {
            QReadLocker guard(&candidate->lock);
            if (candidate->uuid != id || candidate->pairState != NvComputer::PS_PAIRED || candidate->serverCert.isNull()) continue;
            host = *candidate;
            active = true;
            lastRevision.clear();
            monitors.clear();
            privacyState.clear();
            message = QStringLiteral("正在连接文本剪贴板…");
            emit changed();
            poll.start();
            fetch();
            return true;
        }
        return false;
    }
    Q_INVOKABLE void stop() {
        active = false;
        ++generation;
        poll.stop();
        if (worker) worker->requestInterruption();
    }
    Q_INVOKABLE void syncSoon(){
        if(!active)return;
        QTimer::singleShot(100,this,&PeerServices::fetch);
        QTimer::singleShot(350,this,&PeerServices::fetch);
    }
#ifdef JRC_WORKBENCH_VERIFICATION
    static bool verificationClipboard(const QString& certificate,int port,bool expectedComplete){
        QFile input(certificate);if(!input.open(QIODevice::ReadOnly))return false;
        NvComputer host;host.isNvidiaServerSoftware=false;host.activeAddress=NvAddress(QStringLiteral("127.0.0.1"),uint16_t(port+5));
        host.activeHttpsPort=uint16_t(port);host.serverCert=QSslCertificate(input.readAll());
        if(host.serverCert.isNull())return false;
        const auto result=download(host,QString());
        if(!expectedComplete)return !result->complete&&result->revision.isEmpty();
#ifdef Q_OS_WIN
        if(!result->complete||!result->clipboard)return false;
        const std::u16string part=u"中文\U0001f680\r\nplain text\t";
        const auto size=part.size()*sizeof(char16_t)*400000;
        if(GlobalSize(result->clipboard)<size+2)return false;
        const auto* text=static_cast<const char16_t*>(GlobalLock(result->clipboard));if(!text)return false;
        bool same=true;for(size_t i=0;i<400000&&same;++i)same=std::memcmp(text+i*part.size(),part.data(),part.size()*sizeof(char16_t))==0;
        same=same&&text[part.size()*400000]==0;GlobalUnlock(result->clipboard);return same;
#else
        return false;
#endif
    }
#endif
signals:
    void changed();
private:
    struct Result {
        QVariantList monitors;
        QVariantMap privacy;
        std::chrono::steady_clock::time_point metadataAt{};
        QString revision;
        QString status;
        void* clipboard = nullptr;
        bool supported = false;
        bool complete = false;
        ~Result() {
#ifdef Q_OS_WIN
            if (clipboard) GlobalFree(clipboard);
#endif
        }
    };
    static std::shared_ptr<Result> download(NvComputer host, const QString& previous) {
        auto result = std::make_shared<Result>();
        try {
            PairedDesktopClient http(host);
            const auto desktop = http.request(QStringLiteral("/jrc/desktop"));
            if (desktop.value(QStringLiteral("protocol")).toInt() != 1) return result;
            result->supported = true;
            result->monitors = desktop.value(QStringLiteral("displays")).toArray().toVariantList();
            result->privacy = desktop.value(QStringLiteral("privacy")).toObject().toVariantMap();
            result->metadataAt=std::chrono::steady_clock::now();
            result->status = QStringLiteral("文本剪贴板已连接");
#ifdef Q_OS_WIN
            if (QThread::currentThread()->isInterruptionRequested()) return result;
            QUrlQuery query;
            query.addQueryItem(QStringLiteral("revision"),QStringLiteral("0"));
            query.addQueryItem(QStringLiteral("offset"),QStringLiteral("0"));
            auto part = http.request(QStringLiteral("/jrc/clipboard"),query);
            if (!part.value(QStringLiteral("ok")).toBool()) return result;
            const auto revision = part.value(QStringLiteral("revision")).toString();
            result->revision = revision;
            if (revision == previous || !part.value(QStringLiteral("hasText")).toBool()) return result;
            bool valid = false;
            const auto size = part.value(QStringLiteral("bytes")).toString().toULongLong(&valid);
            if (!valid || size % 2 || size > std::numeric_limits<SIZE_T>::max() - 2 || part.value(QStringLiteral("encoding"))!=QStringLiteral("utf-16le")) {result->revision.clear();return result;}
            auto memory = GlobalAlloc(GMEM_MOVEABLE,SIZE_T(size + 2));
            if (!memory) { result->revision.clear();result->status = QStringLiteral("文本过大，当前内存不足；本地剪贴板保持原样。"); return result; }
            result->clipboard = memory;
            auto* destination = static_cast<char*>(GlobalLock(memory));
            if (!destination) {result->revision.clear();return result;}
            struct Unlock { HGLOBAL memory; ~Unlock() { GlobalUnlock(memory); } } unlock{memory};
            quint64 offset = 0;
            for (;;) {
                if (QThread::currentThread()->isInterruptionRequested()) { result->revision.clear(); return result; }
                if (!part.value(QStringLiteral("ok")).toBool() ||
                    part.value(QStringLiteral("encoding"))!=QStringLiteral("utf-16le") ||
                    part.value(QStringLiteral("revision")).toString() != revision ||
                    part.value(QStringLiteral("bytes")).toString().toULongLong() != size ||
                    part.value(QStringLiteral("offset")).toString().toULongLong() != offset) {
                    result->revision.clear(); return result;
                }
                const auto encoded = part.value(QStringLiteral("data")).toString().toLatin1();
                const auto chunk = QByteArray::fromHex(encoded);
                if (encoded.size() > 65536 || chunk.toHex() != encoded.toLower() ||
                    quint64(chunk.size()) != std::min<quint64>(32768,size - offset)) {
                    result->revision.clear(); return result;
                }
                std::memcpy(destination + offset,chunk.constData(),size_t(chunk.size()));
                offset += quint64(chunk.size());
                if (offset == size) break;
                query.clear();
                query.addQueryItem(QStringLiteral("revision"),revision);
                query.addQueryItem(QStringLiteral("offset"),QString::number(offset));
                part = http.request(QStringLiteral("/jrc/clipboard"),query);
            }
            destination[size] = destination[size + 1] = 0;
            result->complete = true;
            result->status = QStringLiteral("文本剪贴板已同步");
#endif
        } catch (...) {
            // No exception text or clipboard content is logged.
            result->revision.clear();
            result->status = result->supported ? QStringLiteral("剪贴板暂时不可用，正在重试。")
                                               : QStringLiteral("对方版本暂不支持文本剪贴板，请更新两端应用。");
        }
        return result;
    }
    void fetch() {
        if(active&&privacyState.value(QStringLiteral("phase"))!=QStringLiteral("unknown")&&
           std::chrono::steady_clock::now()-privacyObservedAt>std::chrono::seconds(3)){
            privacyState.insert(QStringLiteral("phase"),QStringLiteral("unknown"));emit changed();
        }
        if (!active || worker) return;
        const auto current = generation;
#ifdef Q_OS_WIN
        const DWORD localRevision = GetClipboardSequenceNumber();
#else
        const quint32 localRevision = 0;
#endif
        auto result = std::make_shared<std::shared_ptr<Result>>();
        worker = QThread::create([snapshot = host, previous = lastRevision, result] {
            *result = download(snapshot,previous);
        });
        auto* thread = worker;
        connect(thread,&QThread::finished,this,[this,thread,result,current,localRevision] {
            worker = nullptr;
            thread->deleteLater();
            if (!active || current != generation || !*result) return;
            auto reply = *result;
            monitors = reply->monitors;
            privacyState=reply->privacy;
            privacyObservedAt=reply->metadataAt;
            if(std::chrono::steady_clock::now()-privacyObservedAt>std::chrono::seconds(3))privacyState.insert(QStringLiteral("phase"),QStringLiteral("unknown"));
            message = reply->status;
            if (!reply->revision.isEmpty()) {
                lastRevision = reply->revision;
#ifdef Q_OS_WIN
                // A local copy made during transfer wins over an older remote snapshot.
                if (reply->complete && reply->clipboard && GetClipboardSequenceNumber() == localRevision) {
                    auto* window = QGuiApplication::focusWindow();
                    if (!window) for (auto* candidate : QGuiApplication::allWindows()) if (candidate->isVisible()) { window = candidate; break; }
                    if (window && OpenClipboard(reinterpret_cast<HWND>(window->winId()))) {
                        if (EmptyClipboard() && SetClipboardData(CF_UNICODETEXT,reply->clipboard)) reply->clipboard = nullptr;
                        else lastRevision.clear();
                        CloseClipboard();
                    } else lastRevision.clear();
                }
#endif
            }
            emit changed();
        });
        thread->start();
    }
    QTimer poll;
    QThread* worker = nullptr;
    NvComputer host;
    QVariantList monitors;
    QVariantMap privacyState;
    std::chrono::steady_clock::time_point privacyObservedAt{};
    QString message, lastRevision;
    quint64 generation = 0;
    bool active = false;
};
