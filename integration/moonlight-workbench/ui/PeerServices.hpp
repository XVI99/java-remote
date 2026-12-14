#pragma once

#include "backend/computermanager.h"
#include "backend/nvcomputer.h"
#include "backend/nvhttp.h"
#include "PairedDesktopClient.hpp"
#include "TextSyncPolicy.hpp"
#include "LiveFormat.hpp"
#ifdef Q_OS_WIN
#include "ClipboardExchange.hpp"
#include <QClipboard>
#endif
#include "StreamPolicy.hpp"
#include <QGuiApplication>
#include <QJsonDocument>
#include <QJsonObject>
#include <QJsonArray>
#include <QPointer>
#include <QThread>
#include <QTimer>
#include <QElapsedTimer>
#include <QUrlQuery>
#include <QWindow>
#include <limits>
#include <memory>
#include <algorithm>
#include <atomic>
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

#ifdef Q_OS_WIN
namespace ClipboardExchange {
inline Result run(const NvComputer& host,const QString& scope,const QString& remote,DWORD local,bool sending,
                  const std::atomic_uint* spacing) {
    try {
        PairedDesktopClient client(host);
        return exchange(scope,remote,local,sending,
            [&](const QJsonObject& body) { return client.post(QStringLiteral("/jrc/clipboard/v2"),body); },
            [] { return GetClipboardSequenceNumber(); },jrc::clip::read,
            [](const auto& bytes,DWORD expected,DWORD& actual,auto granted) {
                return jrc::clip::publish(bytes,expected,actual,granted);
            },spacing);
    } catch (const std::bad_alloc&) {
        return {status::memory,local,remote};
    } catch (...) {
        // Never log a clipboard payload, endpoint, or session token.
        return {status::busy,local,remote};
    }
}
}
#endif

class PeerServices : public QObject {
    Q_OBJECT
    Q_PROPERTY(QVariantList displays READ displays NOTIFY changed)
    Q_PROPERTY(QVariantMap liveFormat READ liveFormat NOTIFY changed)
    Q_PROPERTY(QString clipboardStatus READ clipboardStatus NOTIFY changed)
    Q_PROPERTY(bool clipboardEnabled READ clipboardEnabled WRITE setClipboardEnabled NOTIFY changed)
    Q_PROPERTY(int encoderKbps READ encoderKbps NOTIFY changed)
    Q_PROPERTY(QVariantMap privacy READ privacy NOTIFY changed)
public:
    explicit PeerServices(QObject* parent = nullptr) : QObject(parent) {
        poll.setInterval(750);
        connect(&poll,&QTimer::timeout,this,&PeerServices::fetch);
#ifdef Q_OS_WIN
        localCopy.setSingleShot(true);
        connect(&localCopy,&QTimer::timeout,this,&PeerServices::fetch);
        connect(QGuiApplication::clipboard(),&QClipboard::dataChanged,this,[this] {
            if (active && controlling && enabled && bundle && pasteGuard.changed(GetClipboardSequenceNumber()))
                localCopy.start(45);
        });
#endif
    }
    ~PeerServices() override {
        stop();
        if (worker) worker->wait();
        if (metadataWorker) metadataWorker->wait();
    }
    int encoderKbps() const { return rate; }
    Q_INVOKABLE void setTransferPressure(bool pressure, bool poor, int kbps) {
#ifdef Q_OS_WIN
        const unsigned ms = JRClipDelayMs(pressure, pressure && poor, kbps);
        if (!!spacing.exchange(ms,std::memory_order_relaxed) != !!ms && clipboardBusy) emit changed();
#else
        Q_UNUSED(pressure)
        Q_UNUSED(poor)
        Q_UNUSED(kbps)
#endif
    }
    QVariantMap liveFormat() const { return format.status(); }
    Q_INVOKABLE bool setVideoFormat(int height, int fps, const QString& screen, int autoKbps=0) {
        if (!active || !format.queue(height,fps,QJsonArray::fromVariantList(monitors),screen,autoKbps)) return false;
        emit changed();
        fetchMetadata();
        return true;
    }
    QVariantList displays() const { return monitors; }
    QString clipboardStatus() const {
        if (enabled && clipboardBusy && spacing.load(std::memory_order_relaxed))
            return QStringLiteral("网络拥塞，正在减速同步剪贴板…");
        return enabled ? message : QStringLiteral("同步已关闭");
    }
    bool clipboardEnabled() const { return enabled; }
    void setClipboardEnabled(bool value) {
        if (enabled == value) return;
        enabled = value;
        ++generation;
        resetClipboard();
        if (worker) worker->requestInterruption();
        message = controlling ? QStringLiteral("等待对端确认控制模式") : QStringLiteral("观看模式不读取剪贴板");
        emit changed();
        fetch();
    }
    // A copy issued inside either viewer wins over an old local CF_HDROP
    // even if automatic sync is disabled or we have not polled the peer yet.
    void noteRemoteCopy() {
#ifdef Q_OS_WIN
        // Called only by a focused, controlling video item. Metadata discovery
        // can lag the input stream, but Ctrl+V still belongs to that desktop.
        pasteGuard.remoteCopy(pasteSequence());
        if (!active || !controlling) return;
        localCopy.stop();
        ++clipboardCycle;
        ++generation;
        if (worker) worker->requestInterruption();
        emit cancelPaste();
#endif
    }
    bool preferRemotePaste() const {
#ifdef Q_OS_WIN
        return pasteGuard.preferRemote(pasteSequence());
#else
        return false;
#endif
    }
    // A fast Ctrl+V can beat the upload. Only the initiating, focused viewer
    // may replay a single paste once the remote clipboard has committed.
    void cancelRequest(quint32 revision) { pasteGuard.cancel(revision); }
    PasteGuard::Action preparePaste(quint32& revision) {
#ifdef Q_OS_WIN
        if (active && controlling && enabled && (bundle || awaitingGrant)) {
            revision = GetClipboardSequenceNumber();
            const auto decision = pasteGuard.request(revision);
            if (decision == PasteGuard::Action::Wait) {
                localCopy.start(0);
                pasteDeadline.start();
            }
            return decision;
        }
#endif
        return PasteGuard::Action::Forward;
    }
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
            resetClipboard();
            monitors.clear();
            privacyState.clear();
            privacyObservedAt = std::chrono::steady_clock::now();
            message = control ? QStringLiteral("正在连接剪贴板…") : QStringLiteral("观看模式不读取剪贴板");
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
        resetClipboard();
        if (worker) worker->requestInterruption();
        message = value ? QStringLiteral("正在连接剪贴板…") : QStringLiteral("观看模式不读取剪贴板");
        emit changed();
        fetch();
    }
    Q_INVOKABLE void stop() {
        active = controlling = false;
        spacing.store(0,std::memory_order_relaxed);
        ++sessionGeneration;
        pasteGuard = {};
        format = {};
        resetClipboard();
        ++generation;
        poll.stop();
        rate = 0;
        if (metadataWorker) metadataWorker->requestInterruption();
        if (worker) worker->requestInterruption();
    }
    Q_INVOKABLE void syncSoon(){
        if(!active)return;
        QTimer::singleShot(35,this,&PeerServices::fetch);
        QTimer::singleShot(125,this,&PeerServices::fetch);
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
    void formatApplied(int height,int fps);
    void clipboardCommitted(quint32 revision);
    void cancelPaste();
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
        const auto current = sessionGeneration;
        auto result = std::make_shared<QJsonObject>();
        const auto change = format.take();
        const auto sequence = clipboardCycle;
        metadataWorker = QThread::create([snapshot = host, result, change] {
            try {
                PairedDesktopClient client(snapshot);
                bool rejected = false;
                if (!change.isEmpty()) rejected = !client.post(QStringLiteral("/jrc/format"),change).value("ok").toBool();
                *result = client.request(QStringLiteral("/jrc/desktop"));
                if (rejected) result->insert(QStringLiteral("_formatRejected"),true);
            } catch (...) {} // A later metadata poll can still confirm a lost POST response.
        });
        auto* thread = metadataWorker;
        connect(thread,&QThread::finished,this,[this,thread,result,current,sequence] {
            metadataWorker = nullptr;
            thread->deleteLater();
            if (!active || current != sessionGeneration || result->value("protocol").toInt() != 1) return;
            if (result->value("_formatRejected").toBool()) format.failed();
            const auto applied = format.observe(result->value("liveFormat").toObject());
            if (applied) emit formatApplied(applied.height,applied.fps);
            if (format.pending()) QTimer::singleShot(140,this,&PeerServices::fetch);
            const auto layout = result->value("displays").toArray();
            if (StreamPolicy::displayLayout(layout).valid()) monitors = layout.toVariantList();
            rate = result->value("encoderKbps").toInt();
            const auto privacy = result->value("privacy").toObject();
            privacyState = privacy.value("authorized").isBool() && privacy.value("phase").isString()
                ? privacy.toVariantMap() : QVariantMap{{QStringLiteral("unsupported"), true}};
            privacyObservedAt = std::chrono::steady_clock::now();
            // A metadata response sampled before our own commit must not
            // resurrect an old revision and start an echo transfer.
            if (sequence == clipboardCycle) fetchClipboard(*result);
            emit changed();
        });
        thread->start();
    }
    void fetch() {
        if (!active) return;
        if (format.expire()) emit changed();
        if (!privacyState.value(QStringLiteral("stale")).toBool() &&
            std::chrono::steady_clock::now()-privacyObservedAt>std::chrono::seconds(3)) {
            rate = 0;
            // Never reuse a stale grant or claim the physical screen is still covered.
            privacyState = {{QStringLiteral("stale"),true}};
            emit changed();
        }
        fetchMetadata();
    }
    void resetClipboard() {
        clipboardBusy = false;
        text.reset();
        bundle = false;
        localCopy.stop();
        awaitingGrant = active && controlling && enabled;
#ifdef Q_OS_WIN
        pasteGuard.begin(awaitingGrant ? GetClipboardSequenceNumber() : 0);
#endif
        ++clipboardCycle;
        emit cancelPaste();
    }
#ifdef Q_OS_WIN
    static DWORD pasteSequence() {
#ifdef JRC_WORKBENCH_VERIFICATION
        if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_DIR")) return 17;
#endif
        return GetClipboardSequenceNumber();
    }
    void syncBundle(DWORD local, const QString& remote, bool sending) {
        const auto scope = text.currentScope();
        const auto current = generation;
        auto result = std::make_shared<ClipboardExchange::Result>();
        clipboardBusy = true;
        // The destructor interrupts and joins the worker before destroying spacing.
        worker = QThread::create([snapshot=host,scope,remote,local,sending,result,pace=&spacing] {
            *result = ClipboardExchange::run(snapshot,scope,remote,local,sending,pace);
        });
        auto* thread = worker;
        connect(thread,&QThread::finished,this,[this,thread,result,current,sending,local] {
            worker = nullptr;
            thread->deleteLater();
            clipboardBusy = false;
            if (!active || !controlling || !enabled || !bundle || current != generation) return;
            ++clipboardCycle;
            using State = jrc::clip::status;
            if (result->state == State::ok || result->state == State::omitted) {
                // A pull publishes on the worker before this queued callback.
                // A Ctrl+V in that gap saw the new local revision and queued an
                // upload. The peer already owns this copy, so deliver the key
                // exactly once instead of discarding it when resetting the guard.
                const bool pasteAfterPull = !sending && pasteGuard.pending(result->local);
                if (sending && result->state == State::omitted) pasteGuard.skipped(local);
                else if (sending) pasteGuard.reset(result->local);
                else pasteGuard.remoteCopy(result->local);
                text.accept(result->remote);
                message = result->state == State::ok ? QStringLiteral("已同步 · 文本、图片和富文本")
                            : sending ? QStringLiteral("已跳过受保护或不支持的本机内容")
                                      : QStringLiteral("双向同步已连接");
                if (sending && result->state == State::ok && GetClipboardSequenceNumber() == local)
                    emit clipboardCommitted(local);
                else if (pasteAfterPull && GetClipboardSequenceNumber() == result->local)
                    emit clipboardCommitted(result->local);
                else if (sending) emit cancelPaste();
            } else if (result->state == State::memory || result->state == State::invalid) {
                if (sending) pasteGuard.skipped(local);
                else { pasteGuard.reset(local); text.accept(result->remote); }
                emit cancelPaste();
                message = result->state == State::memory ? QStringLiteral("内存不足，未能同步本次复制")
                                                        : QStringLiteral("不支持此剪贴板内容");
            } else {
                message = QStringLiteral("剪贴板已变化或正被占用，正在重试");
                if (pasteGuard.pending(GetClipboardSequenceNumber())) localCopy.start(100);
            }
            emit changed();
            if (pasteGuard.changed(GetClipboardSequenceNumber()) && result->state==State::ok) localCopy.start(30);
        });
        message = sending ? QStringLiteral("正在发送剪贴板…") : QStringLiteral("正在接收剪贴板…");
        thread->start();
        emit changed();
    }
#endif
    void fetchClipboard(const QJsonObject& report) {
#ifdef JRC_WORKBENCH_VERIFICATION
        // The local watch-only media fixture never opens either personal clipboard.
        if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_LOOPBACK")) return;
#endif
        if (!controlling || !enabled) return;
        if (!report.contains("sessionAccess")) awaitingGrant = false;
        const auto prior = text.currentScope();
        const auto action = text.observe(report, controlling);
        const auto scope = text.currentScope();
        if (scope != prior) {
            ++generation;
            if (worker) worker->requestInterruption();
            bundle = false;
#ifdef Q_OS_WIN
            bundle = !scope.isEmpty() && report.value("clipboardBundle").toInt()==2;
            // The baseline was taken at the start of authorized control. Do
            // not lose a new copy made while the first HTTPS report was in flight.
            // On a scope change never carry clipboard changes across grants.
            if (!awaitingGrant || !bundle) {
                pasteGuard.reset(GetClipboardSequenceNumber());
                emit cancelPaste();
            }
            awaitingGrant = false;
#endif
            message = scope.isEmpty() ? QStringLiteral("等待对端确认控制模式") :
                      bundle ? QStringLiteral("双向同步已连接 · 文本、图片和富文本") : QStringLiteral("旧版主机仅支持接收文本");
        }
        if (worker) return;
#ifdef Q_OS_WIN
        if (bundle) {
            const auto latest = report.value("clipboardRevision").toString();
            const auto local = GetClipboardSequenceNumber();
            if (pasteGuard.pending(local) && pasteDeadline.hasExpired(120000)) {
                pasteGuard.cancel(local);
                emit cancelPaste();
            }
            const bool sending = pasteGuard.upload(local);
            if (sending && latest != text.previous() && !pasteGuard.pending(local)) {
                // Preserve independent copies until the user picks a direction.
                // An explicit paste retries against the peer's current revision.
                pasteGuard.skipped(local);
                text.accept(latest);
                emit cancelPaste();
                message = QStringLiteral("已分别保留两端的复制内容");
            } else if (sending || action == TextSyncPolicy::Action::Download) {
                syncBundle(local,latest,sending);
            }
            return;
        }
#endif
        if (action == TextSyncPolicy::Action::Idle) return;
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
    std::atomic_uint spacing{0};
    bool clipboardBusy = false;
    QTimer poll, localCopy;
    QElapsedTimer pasteDeadline;
    quint64 clipboardCycle = 0;
    PasteGuard pasteGuard;
    bool enabled = true, bundle = false, awaitingGrant = false;
    int rate = 0;
    QThread* metadataWorker = nullptr;
    QThread* worker = nullptr;
    NvComputer host;
    QVariantList monitors;
    QVariantMap privacyState;
    std::chrono::steady_clock::time_point privacyObservedAt{};
    QString message;
    LiveFormat format;
    TextSyncPolicy text;
    bool controlling = false;
    quint64 generation = 0, sessionGeneration = 0;
    bool active = false;
};
