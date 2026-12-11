#pragma once

#include <QObject>
#include <QProcess>
#include <QVariantMap>
#include <QDir>
#include <QFileInfo>
#include <QCoreApplication>
#include <QJsonDocument>
#include <QJsonObject>

class LocalAccess : public QObject {
    Q_OBJECT
    Q_PROPERTY(QVariantMap state READ state NOTIFY changed)
    Q_PROPERTY(bool busy READ busy NOTIFY changed)
public:
    explicit LocalAccess(QObject* parent = nullptr) : QObject(parent) {
        connect(&process, &QProcess::readyReadStandardOutput, this, [this] {
            buffer += process.readAllStandardOutput();
            if (buffer.size() > 131072) {
                process.kill();
                fail(QStringLiteral("本机访问组件返回异常。"));
                return;
            }
            while (buffer.contains('\n')) {
                const auto newline = buffer.indexOf('\n');
                const auto line = buffer.left(newline);
                buffer.remove(0,newline+1);
                QJsonParseError error;
                const auto response = QJsonDocument::fromJson(line,&error);
                if (error.error != QJsonParseError::NoError || !response.isObject()) {
                    process.kill();
                    fail(QStringLiteral("无法读取本机访问状态。"));
                    return;
                }
                values = response.object().toVariantMap();
                waiting = false;
                emit changed();
            }
        });
        connect(&process, &QProcess::readyReadStandardError, this, [this] { process.readAllStandardError(); });
        connect(&process, &QProcess::errorOccurred, this, [this](QProcess::ProcessError error) {
            if (error == QProcess::FailedToStart) fail(QStringLiteral("本机访问组件缺失，请使用完整应用包。"));
        });
        connect(&process, qOverload<int,QProcess::ExitStatus>(&QProcess::finished), this, [this] {
            waiting = false;
            values.insert(QStringLiteral("running"),false);
            values.insert(QStringLiteral("message"),QStringLiteral("本机访问已停止"));
            emit changed();
        });
    }

    ~LocalAccess() override {
        process.closeWriteChannel();
        if (process.state() != QProcess::NotRunning && !process.waitForFinished(1200)) {
            process.kill();
            process.waitForFinished(1000);
        }
    }

    QVariantMap state() const { return values; }
    bool busy() const { return waiting; }

    Q_INVOKABLE void initialize() {
        if (process.state() != QProcess::NotRunning) return;
        const QDir client(QCoreApplication::applicationDirPath());
        QString program = QDir::cleanPath(client.absoluteFilePath("../JavaRemote.exe"));
        if (!QFileInfo(program).isFile()) program = QDir::cleanPath(client.absoluteFilePath("../JavaRemote/JavaRemote.exe"));
        process.setProgram(program);
        process.setArguments({QStringLiteral("--workbench-local-access")});
        process.setWorkingDirectory(QFileInfo(program).absolutePath());
        waiting = true;
        buffer.clear();
        process.start();
        emit changed();
    }

    Q_INVOKABLE bool request(QVariantMap arguments) {
        if (waiting || process.state() != QProcess::Running) return false;
        auto data = QJsonDocument(QJsonObject::fromVariantMap(arguments)).toJson(QJsonDocument::Compact);
        data.append('\n');
        if (data.size() > 4096 || process.write(data) != data.size()) return false;
        waiting = true;
        emit changed();
        return true;
    }

signals:
    void changed();

private:
    void fail(const QString& message) {
        waiting = false;
        values.insert(QStringLiteral("running"),false);
        values.insert(QStringLiteral("message"),message);
        emit changed();
    }
    QProcess process;
    QByteArray buffer;
    QVariantMap values;
    bool waiting = false;
};
