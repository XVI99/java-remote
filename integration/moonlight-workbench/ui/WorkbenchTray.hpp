#pragma once

#include <QObject>
#include <QPointer>
#include <QWindow>
#include <memory>

// Only the workbench owns a tray icon. Stream workers never construct this type.
class WorkbenchTray : public QObject {
    Q_OBJECT
    Q_PROPERTY(bool sessionAvailable MEMBER sessionAvailable)
    Q_PROPERTY(bool online MEMBER online WRITE setOnline)
    Q_PROPERTY(bool serviceUnavailable MEMBER serviceUnavailable WRITE setServiceUnavailable)
public:
    explicit WorkbenchTray(QObject* parent = nullptr);
    ~WorkbenchTray() override;

    Q_INVOKABLE void attach(QWindow* window);
    Q_INVOKABLE bool hideToTray();
    void setOnline(bool value);
    void setServiceUnavailable(bool value);

signals:
    void showSession();
    void resumed();
    void retryRequested();
    void exitRequested();

private:
    struct Native;
    std::unique_ptr<Native> native;
    QPointer<QWindow> mainWindow;
    bool online = false;
    bool serviceUnavailable = false;
    bool sessionAvailable = false;
    bool exiting = false;
    bool maximized = false;
    void restore();
    void requestExit();
};
