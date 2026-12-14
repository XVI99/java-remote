#pragma once

#include <QClipboard>
#include <QDesktopServices>
#include <QDir>
#include <QFileInfo>
#include <QGuiApplication>
#include <QJsonDocument>
#include <QJsonObject>
#include <QMimeData>
#include <QProcess>
#include <QQueue>
#include <QTimer>
#include <QUrl>
#include <QVariantMap>
#include <functional>
#ifdef Q_OS_WIN
#include <QtCore/qt_windows.h>
#endif

// Only the paths selected by a user gesture go over the private helper pipe.
// A single in-flight transfer request bounds progress polling independently of
// status, login and pairing. No file I/O or network requests run in the viewer.
class TransferBridge final {
public:
    TransferBridge(QProcess& helper, std::function<void()> changed)
        : process(helper), notify(changed) {
        poll.setSingleShot(true);
        QObject::connect(&poll, &QTimer::timeout, &poll, [this] {
            if (enabled && !waiting) dispatch({{"action","status"}});
        });
        clearError.setSingleShot(true);
        QObject::connect(&clearError, &QTimer::timeout, &clearError, [this] {
            snapshot.insert("error",QString());
            notify();
        });
    }

    QVariantMap state() const { return snapshot; }
    std::function<void(QVariantMap&)> addControlProof;

    void setEnabled(bool active) {
        if (active == enabled && (active || snapshot.isEmpty())) return;
        enabled = active;
        if (enabled) {
            poll.start(0);
            return;
        }
        poll.stop();
        clearError.stop();
        pending.clear();
        waiting = false;
        activeAction.clear();
        context = dispatched = {};
        snapshot.clear();
        notify();
    }

    void setContext(const QString& address, bool controlling, bool impaired) {
        const Context next{address,controlling,impaired};
        if (!enabled || context == next) return;
        context = next;
        if (!waiting) poll.start(0);
    }

    void accept(QVariantMap response) {
        if (!enabled || !waiting) return;
        waiting = false;
        const bool browsing = response.take("browserPending").toBool();
        const auto action = activeAction;
        activeAction.clear();
        const auto folder = QDir::fromNativeSeparators(response.take("openInbox").toString());
        if (action == "openInbox" && response.value("error").toString().isEmpty()) {
            // The helper has rechecked the approved directory, including its volume identity.
            if (!localPath(folder) || !QFileInfo(folder).isDir() ||
                    !QDesktopServices::openUrl(QUrl::fromLocalFile(folder)))
                response.insert("error",QStringLiteral("无法打开接收目录，请检查本机文件夹权限。"));
        }
        if (action == "chooseInbox" || action == "resetInbox") clearError.stop();
        if (!response.value("error").toString().isEmpty()) clearError.start(5000);
        else if (clearError.isActive()) response.insert("error",snapshot.value("error"));
        if (snapshot != response) {
            snapshot = response;
            notify();
        }
        if (waiting || !enabled) return;
        if (!pending.isEmpty()) {
            dispatch(pending.dequeue());
            return;
        }
        // A queued action already carries the latest context. Otherwise flush
        // a changed level immediately, coalescing any transitions that reverted
        // while the previous request was in flight.
        if (!(context == dispatched)) {
            dispatch({{"action","status"}});
            return;
        }
        bool active = !context.viewer.isEmpty();
        const auto jobs = snapshot.value("jobs").toList();
        for (const auto& job : jobs) {
            const auto phase = job.toMap().value("state").toString();
            if (phase == "running" || phase == "queued" || phase == "preparing" || phase == "waiting") {
                active = true;
                break;
            }
        }
        // Listings are produced asynchronously by the helper. Only poll faster
        // while a page is pending; never hold up a transfer or account request.
        poll.start(browsing ? 100 : active ? 500 : 1500);
    }

    static bool hasFileClipboard() {
#ifdef JRC_WORKBENCH_VERIFICATION
        if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_DIR")) return false;
#endif
#ifdef Q_OS_WIN
        // Text URLs from browsers must not turn an ordinary paste into a file send.
        return IsClipboardFormatAvailable(CF_HDROP) != 0;
#else
        const auto* mime = QGuiApplication::clipboard()->mimeData();
        if (mime) for (const auto& url : mime->urls()) if (url.isLocalFile()) return true;
        return false;
#endif
    }

    bool paste(const QString& address, const QString& id, const QString& inbox, const QString& destination = {}) {
        QVariantList urls;
        if (hasFileClipboard()) {
            const auto* mime = QGuiApplication::clipboard()->mimeData();
            if (mime) for (const auto& url : mime->urls()) urls.append(url);
        }
        if (urls.isEmpty()) return fail(QStringLiteral("请先在文件资源管理器中复制文件或文件夹。"));
        return sendFiles(address,urls,id,inbox,destination);
    }

    bool sendFiles(const QString& address, const QVariantList& urls, const QString& id, const QString& inbox,
                   const QString& destination = {}) {
        if (address.isEmpty() || id.isEmpty()) return fail(QStringLiteral("请选择接收设备。"));
        if (urls.isEmpty() || urls.size() > 32) return fail(QStringLiteral("一次可选择 1 至 32 个文件或文件夹。"));
        QStringList paths;
        for (const auto& value : urls) {
            const QUrl url = value.toUrl();
            const auto path = QDir::fromNativeSeparators(url.toLocalFile());
            if (!url.isValid() || !url.isLocalFile() || !url.authority().isEmpty() ||
                url.hasQuery() || url.hasFragment() || !localPath(path))
                return fail(QStringLiteral("只支持本机磁盘上的文件和文件夹。"));
            paths.append(QDir::toNativeSeparators(path));
        }
        return queueFiles(false,address,paths,id,inbox,destination);
    }

    bool browse(const QString& side, const QString& path, int offset,
                const QString& address, const QString& id, const QString& serial) {
        const bool remote = side == "remote";
        if ((!remote && side != "local") || serial.isEmpty() || offset < 0 ||
                (remote && (address.isEmpty() || id.isEmpty()))) return false;
        return enqueue({{"action","browse"},{"side",side},{"path",path},{"offset",offset},
                        {"address",remote ? address : QString()},{"target",remote ? id : QString()},
                        {"serial",serial}});
    }

    bool transferPaths(bool pull, const QString& address, const QVariantList& sources,
                       const QString& id, const QString& inbox, const QString& destination) {
        if (address.isEmpty() || id.isEmpty()) return fail(QStringLiteral("请选择传输设备。"));
        if (sources.isEmpty() || sources.size() > 32) return fail(QStringLiteral("一次可传输 1 至 32 个项目。"));
        QStringList paths;
        for (const auto& source : sources) {
            const auto path = source.toString();
            // Remote paths are opaque, including iPad virtual paths. Do not
            // resolve them on this machine or convert characters like # to URLs.
            if (path.isEmpty() || path.contains(QChar::Null) ||
                (!pull && !localPath(QDir::fromNativeSeparators(path))))
                return fail(QStringLiteral("文件路径无效，请刷新目录后重试。"));
            paths.append(path);
        }
        return queueFiles(pull,address,paths,id,inbox,destination);
    }

    void requestCopy(const QString& address, const QString& id) {
        if (enabled && context.control && !id.isEmpty() && !address.isEmpty() && address == context.viewer)
            enqueue({{"action","copy"},{"address",address},{"target",id}});
    }

    bool action(const QString& name, const QString& id) {
        if (name != "pause" && name != "resume" && name != "cancel" && name != "clear") return false;
        return enqueue({{"action",name},{"id",id}});
    }

    bool chooseInbox(const QUrl& url) {
        const auto path = QDir::fromNativeSeparators(url.toLocalFile());
        if (!url.isValid() || !url.isLocalFile() || !url.authority().isEmpty() ||
            url.hasQuery() || url.hasFragment() || !localPath(path))
            return fail(QStringLiteral("请选择本机磁盘上的普通文件夹。"));
        return enqueue({{"action","chooseInbox"},{"path",QDir::toNativeSeparators(path)}});
    }
    bool resetInbox() { return enqueue({{"action","resetInbox"}}); }
    bool openInbox(const QString& job) { return enqueue({{"action","openInbox"},{"id",job}}); }

private:
    struct Context {
        QString viewer;
        bool control = false, congested = false;
        bool operator==(const Context& other) const {
            return viewer == other.viewer && control == other.control && congested == other.congested;
        }
    };

    static bool localPath(const QString& path) {
        if (path.isEmpty() || path.contains(QChar::Null) || path.startsWith("//") || !QDir::isAbsolutePath(path)) return false;
#ifdef Q_OS_WIN
        return path.size() > 3 && path.at(0).isLetter() && path.mid(1,2) == ":/" && path.indexOf(':',2) < 0;
#else
        return path.startsWith('/');
#endif
    }

    bool fail(const QString& message) {
        snapshot.insert("error",message);
        clearError.start(5000);
        notify();
        return false;
    }

    bool queueFiles(bool pull, const QString& address, const QStringList& sources,
                    const QString& id, const QString& inbox, const QString& destination) {
        if (destination.contains(QChar::Null) ||
                (pull && !destination.isEmpty() && !localPath(QDir::fromNativeSeparators(destination))))
            return fail(QStringLiteral("请选择有效的目标文件夹。"));
        QVariantMap command{{"action",pull ? "pull" : "send"},{"address",address},{"target",id},{"paths",sources},
                            {"inbox",pull || !destination.isEmpty() ? QString() : inbox}};
        if (!destination.isEmpty()) command.insert("destination",destination);
        return enqueue(command);
    }

    bool enqueue(const QVariantMap& command) {
        if (!enabled || process.state() != QProcess::Running)
            return fail(QStringLiteral("文件传输服务未就绪，请检查登录状态。"));
        if (!waiting) return dispatch(command);
        if (command.value("action") == "browse") {
            // Navigation supersedes an unsent page request, never a user transfer.
            for (auto& item : pending) {
                if (item.value("action") == "browse" && item.value("side") == command.value("side")) {
                    item = command;
                    return true;
                }
            }
        }
        if (pending.size() >= 8) return fail(QStringLiteral("正在处理上一个操作，请稍后再试。"));
        pending.enqueue(command);
        return true;
    }

    bool dispatch(QVariantMap command) {
        poll.stop();
        command.insert("command","transfer");
        const auto sending = context;
        command.insert("viewer",sending.viewer);
        command.insert("control",sending.control);
        command.insert("congested",sending.congested);
        if (addControlProof) addControlProof(command);
        auto data = QJsonDocument(QJsonObject::fromVariantMap(command)).toJson(QJsonDocument::Compact);
        data.append('\n');
        if (data.size() > 65536 || process.write(data) != data.size()) {
            poll.start(1500);
            return fail(data.size() > 65536 ? QStringLiteral("文件路径总长度超出限制，请分批发送。")
                                            : QStringLiteral("无法连接文件传输组件。"));
        }
        dispatched = sending;
        activeAction = command.value("action").toString();
        waiting = true;
        return true;
    }

    QProcess& process;
    std::function<void()> notify;
    QTimer poll, clearError;
    QVariantMap snapshot;
    QQueue<QVariantMap> pending;
    QString activeAction;
    Context context, dispatched;
    bool enabled = false, waiting = false;
};
