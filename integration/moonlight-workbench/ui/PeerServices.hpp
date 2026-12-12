#pragma once

#include "backend/computermanager.h"
#include "backend/nvcomputer.h"
#include "backend/nvhttp.h"
#include "PairedDesktopClient.hpp"
#include "TextSyncPolicy.hpp"
#include "StreamPolicy.hpp"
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
#include <QProcess>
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
    Q_PROPERTY(int encoderKbps READ encoderKbps NOTIFY changed)
    Q_PROPERTY(QVariantMap privacy READ privacy NOTIFY changed)
public:
    explicit PeerServices(QObject* parent = nullptr) : QObject(parent) {
        poll.setInterval(750);
        connect(&poll,&QTimer::timeout,this,&PeerServices::fetch);
    }
    ~PeerServices() override {
        stop();
        if (worker) worker->wait();
        if (metadataWorker) metadataWorker->wait();
    }
    int encoderKbps() const { return rate; }
    QVariantList displays() const { return monitors; }
    QString clipboardStatus() const { return message; }
    QVariantMap privacy()const{return privacyState;}
    Q_INVOKABLE bool start(ComputerManager* manager, const QString& id, bool control) {
        stop();
        if (!manager) return false;
        for (auto* candidate : manager->getComputers()) {
            QReadLocker guard(&candidate->lock);
            if (candidate->uuid != id || candidate->pairState != NvComputer::PS_PAIRED || candidate->serverCert.isNull()) continue;
            host = *candidate;
            active = true;
            controlling = control;
            text.reset();
            monitors.clear();
            privacyState.clear();
            privacyObservedAt = std::chrono::steady_clock::now();
            message = control ? QStringLiteral("正在连接文本剪贴板…") : QStringLiteral("观看模式不读取剪贴板");
            emit changed();
            poll.start();
            fetch();
            return true;
        }
        return false;
    }
    Q_INVOKABLE void setControl(bool value) {
        if (!active || controlling == value) return;
        ++generation;
        controlling = value;
        text.reset();
        if (worker) worker->requestInterruption();
        message = value ? QStringLiteral("正在连接文本剪贴板…") : QStringLiteral("观看模式不读取剪贴板");
        emit changed();
        fetch();
    }
    Q_INVOKABLE void stop() {
        active = controlling = false;
        text.reset();
        ++generation;
        poll.stop();
        rate = 0;
        if (metadataWorker) metadataWorker->requestInterruption();
        if (worker) worker->requestInterruption();
    }
    Q_INVOKABLE void syncSoon(){
        if(!active)return;
        QTimer::singleShot(100,this,&PeerServices::fetch);
        QTimer::singleShot(350,this,&PeerServices::fetch);
    }
#ifdef Q_OS_WIN
    enum class WriteResult { Committed, Superseded, Busy };
    static WriteResult publishText(HWND owner, DWORD expected, void*& memory) {
        if (!owner || !memory || !OpenClipboard(owner)) return WriteResult::Busy;
        struct Guard { ~Guard(){ CloseClipboard(); } } guard;
        if (GetClipboardSequenceNumber() != expected) return WriteResult::Superseded;
        if (!EmptyClipboard() || !SetClipboardData(CF_UNICODETEXT, memory)) return WriteResult::Busy;
        memory = nullptr; // Windows now owns the allocation.
        return WriteResult::Committed;
    }
#endif
#ifdef JRC_WORKBENCH_VERIFICATION
    void verificationMetadata(QString phase, bool authorized, int kbps) {
        Q_ASSERT(!active);
        privacyState = {{QStringLiteral("phase"),phase},{QStringLiteral("authorized"),authorized}};
        rate = kbps;
        emit changed();
    }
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
        same=same&&text[part.size()*400000]==0;
        QProcess child;
        auto env=QProcessEnvironment::systemEnvironment();
        env.insert("JRC_WORKBENCH_VERIFY_CLIPBOARD_STATION","1");
        child.setProcessEnvironment(env);
        child.start(QCoreApplication::applicationFilePath(),QStringList{});
        same = same && child.waitForStarted() && child.write(reinterpret_cast<const char*>(text),size+2)==qint64(size+2);
        GlobalUnlock(result->clipboard);
        child.closeWriteChannel();
        const bool finished=child.waitForFinished(50000);
        if (!same || !finished || child.exitStatus()!=QProcess::NormalExit) return false;
        if (child.exitCode()==77) {
            qInfo("PASS exact Win32 EDIT round trip; SKIP OS clipboard because the private window station is unavailable");
            return true;
        }
        if (child.exitCode()!=0) qCritical()<<"Private clipboard station failed"<<child.exitCode();
        else qInfo("PASS private Win32 clipboard paste, copy and local revision conflict");
        return child.exitCode()==0;
#else
        return false;
#endif
    }
#endif
signals:
    void changed();
private:
    struct Result {
        QString revision;
        QString status;
        void* clipboard = nullptr;
        bool complete = false;
        ~Result() {
#ifdef Q_OS_WIN
            if (clipboard) GlobalFree(clipboard);
#endif
        }
    };
    static std::shared_ptr<Result> download(NvComputer host, const QString& previous,
                                            const QString& scope = {}, bool baselineOnly = false) {
        auto result = std::make_shared<Result>();
        try {
            PairedDesktopClient http(host);
            result->status = QStringLiteral("文本剪贴板已连接");
#ifdef Q_OS_WIN
            if (QThread::currentThread()->isInterruptionRequested()) return result;
            QUrlQuery query;
            if (!scope.isEmpty()) query.addQueryItem(QStringLiteral("scope"),scope);
            query.addQueryItem(QStringLiteral("revision"),QStringLiteral("0"));
            query.addQueryItem(QStringLiteral("offset"),QStringLiteral("0"));
            auto part = http.request(QStringLiteral("/jrc/clipboard"),query);
            if (!part.value(QStringLiteral("ok")).toBool()) return result;
            const auto revision = part.value(QStringLiteral("revision")).toString();
            result->revision = revision;
            if (baselineOnly || revision == previous || !part.value(QStringLiteral("hasText")).toBool()) return result;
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
                if (!scope.isEmpty()) query.addQueryItem(QStringLiteral("scope"),scope);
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
            result->status = QStringLiteral("剪贴板暂时不可用，正在重试。");
        }
        return result;
    }
    // A large clipboard can take seconds. Poll the privacy lease and layout independently.
    void fetchMetadata() {
        if (metadataWorker) return;
        const auto current = generation;
        auto result = std::make_shared<QJsonObject>();
        metadataWorker = QThread::create([snapshot = host, result] {
            try { *result = PairedDesktopClient(snapshot).request(QStringLiteral("/jrc/desktop")); }
            catch (...) {} // Retain the last verified layout on transient failures.
        });
        auto* thread = metadataWorker;
        connect(thread,&QThread::finished,this,[this,thread,result,current] {
            metadataWorker = nullptr;
            thread->deleteLater();
            if (!active || current != generation || result->value("protocol").toInt() != 1) return;
            const auto layout = result->value("displays").toArray();
            if (StreamPolicy::displayLayout(layout).valid()) monitors = layout.toVariantList();
            rate = result->value("encoderKbps").toInt();
            const auto privacy = result->value("privacy").toObject();
            privacyState = privacy.value("authorized").isBool() && privacy.value("phase").isString()
                ? privacy.toVariantMap() : QVariantMap{{QStringLiteral("unsupported"), true}};
            privacyObservedAt = std::chrono::steady_clock::now();
            fetchClipboard(*result);
            emit changed();
        });
        thread->start();
    }
    void fetch() {
        if (!active) return;
        if (!privacyState.value(QStringLiteral("stale")).toBool() &&
            std::chrono::steady_clock::now()-privacyObservedAt>std::chrono::seconds(3)) {
            rate = 0;
            // Never reuse a stale grant or claim the physical screen is still covered.
            privacyState = {{QStringLiteral("stale"),true}};
            emit changed();
        }
        fetchMetadata();
    }
    void fetchClipboard(const QJsonObject& report) {
#ifdef JRC_WORKBENCH_VERIFICATION
        // The local watch-only media fixture never opens either personal clipboard.
        if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_LOOPBACK")) return;
#endif
        if (!controlling) return;
        const auto prior = text.currentScope();
        const auto action = text.observe(report, controlling);
        const auto scope = text.currentScope();
        if (scope != prior) {
            ++generation;
            if (worker) worker->requestInterruption();
            message = scope.isEmpty() ? QStringLiteral("等待对端确认控制模式") : QStringLiteral("文本剪贴板已连接");
        }
        if (worker || action == TextSyncPolicy::Action::Idle) return;
        const auto current = generation;
#ifdef Q_OS_WIN
        const DWORD localRevision = GetClipboardSequenceNumber();
#else
        const quint32 localRevision = 0;
#endif
        auto result = std::make_shared<std::shared_ptr<Result>>();
        worker = QThread::create([snapshot = host, previous = text.previous(), scope, action, result] {
            *result = download(snapshot,previous,scope,action == TextSyncPolicy::Action::Baseline);
        });
        auto* thread = worker;
        connect(thread,&QThread::finished,this,[this,thread,result,current,localRevision] {
            worker = nullptr;
            thread->deleteLater();
            if (!active || !controlling || current != generation || !*result) return;
            auto reply = *result;
            message = reply->status;
            if (!reply->revision.isEmpty()) {
                bool accepted = true;
#ifdef Q_OS_WIN
                // A local copy made during transfer wins over an older remote snapshot.
                if (reply->complete && reply->clipboard) {
                    auto* window = QGuiApplication::focusWindow();
                    if (!window) for (auto* candidate : QGuiApplication::allWindows()) if (candidate->isVisible()) { window = candidate; break; }
                    const auto status=publishText(window ? reinterpret_cast<HWND>(window->winId()) : nullptr,
                                                  localRevision,reply->clipboard);
                    if (status == WriteResult::Busy) {
                        accepted = false;
                        message=QStringLiteral("本机剪贴板正在使用，稍后重试。");
                    } else if (status == WriteResult::Superseded) {
                        message=QStringLiteral("已保留本机新复制的文本。");
                    }
                }
#endif
                if (accepted) text.accept(reply->revision);
            }
            emit changed();
        });
        thread->start();
    }
    QTimer poll;
    int rate = 0;
    QThread* metadataWorker = nullptr;
    QThread* worker = nullptr;
    NvComputer host;
    QVariantList monitors;
    QVariantMap privacyState;
    std::chrono::steady_clock::time_point privacyObservedAt{};
    QString message;
    TextSyncPolicy text;
    bool controlling = false;
    quint64 generation = 0;
    bool active = false;
};
