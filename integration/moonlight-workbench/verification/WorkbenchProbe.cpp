#include <QColor>
#include <QCoreApplication>
#include <QDebug>
#include <QDir>
#include <QGuiApplication>
#include <QImage>
#include <QJSValue>
#include <QQuickItem>
#include <QQuickWindow>
#include <QSaveFile>
#include <QStringList>
#include <QStyleHints>
#include <QTest>
#include <QTimer>
#include <QVariant>

#include <algorithm>
#include <cmath>

static bool applyVerificationQuality(QObject* item)
{
    const QStringList sizeOptions{QStringLiteral("720"), QStringLiteral("1080"), QStringLiteral("1440")};
    const QStringList rateOptions{QStringLiteral("30"), QStringLiteral("60")};
    const auto quality = qEnvironmentVariable("JRC_WORKBENCH_VERIFY_QUALITY", QStringLiteral("1080p30")).split('p');
    if (quality.size() != 2) return false;
    const int sizeIndex = sizeOptions.indexOf(quality.at(0));
    const int rateIndex = rateOptions.indexOf(quality.at(1));
    bool bitrateParsed = false;
    const int targetMbps = qEnvironmentVariable("JRC_WORKBENCH_VERIFY_MBPS", QStringLiteral("12")).toInt(&bitrateParsed);
    if (sizeIndex < 0 || rateIndex < 0 || !bitrateParsed || targetMbps < 1 || targetMbps > 60) return false;

    auto* resolution = item->findChild<QObject*>(QStringLiteral("workbenchResolution"));
    auto* frameRate = item->findChild<QObject*>(QStringLiteral("workbenchFrameRate"));
    auto* bitrate = item->findChild<QObject*>(QStringLiteral("workbenchBitrate"));
    auto* apply = item->findChild<QObject*>(QStringLiteral("workbenchApplyQuality"));
    return resolution && resolution->setProperty("currentIndex", sizeIndex) &&
            frameRate && frameRate->setProperty("currentIndex", rateIndex) &&
            bitrate && bitrate->setProperty("value", double(targetMbps)) && apply && QMetaObject::invokeMethod(apply, "clicked");
}

static QQuickItem* menuItemAt(QObject* popup, int index)
{
    auto* list = popup->property("contentItem").value<QQuickItem*>();
    QQuickItem* row = nullptr;
    if (list) QMetaObject::invokeMethod(list, "itemAtIndex", Q_RETURN_ARG(QQuickItem*, row), Q_ARG(int, index));
    return row;
}

static QPoint centerInWindow(QQuickItem* item)
{
    return item->mapToScene(QPointF(item->width() / 2, item->height() / 2)).toPoint();
}

static bool checkMenuRows(QQuickItem* select, QObject* popup, int highlighted)
{
    const auto colorOf = [](QObject* owner, const char* property) {
        auto* visual = owner->property(property).value<QQuickItem*>();
        return visual ? visual->property("color").value<QColor>() : QColor();
    };
    const auto luminance = [](const QColor& color) {
        const auto linear = [](double channel) {
            return channel <= 0.04045 ? channel / 12.92 : std::pow((channel + 0.055) / 1.055, 2.4);
        };
        return 0.2126 * linear(color.redF()) + 0.7152 * linear(color.greenF()) + 0.0722 * linear(color.blueF());
    };
    const QColor base = colorOf(popup, "background");
    const int selected = select->property("currentIndex").toInt();
    for (int index = 0; index < select->property("count").toInt(); ++index) {
        auto* row = menuItemAt(popup, index);
        if (!row || row->property("text").toString().isEmpty()) {
            qCritical() << "Missing dropdown item or label" << select->objectName() << index;
            return false;
        }
        auto* check = row->property("indicator").value<QQuickItem*>();
        const bool isHighlighted = row->property("highlighted").toBool();
        if (!check || check->isVisible() != (index == selected) || isHighlighted != (index == highlighted)) {
            qCritical() << "Unexpected dropdown highlight or selection" << select->objectName() << index
                        << "selected" << selected << "expected highlight" << highlighted
                        << "highlighted" << isHighlighted << "check visible" << (check && check->isVisible());
            return false;
        }
        const QColor foreground = colorOf(row, "contentItem");
        const QColor fill = colorOf(row, "background");
        const QColor background = fill.alpha() == 0 ? base : fill;
        if (!foreground.isValid() || !fill.isValid() || !background.isValid()) return false;
        const double textLight = luminance(foreground);
        const double backgroundLight = luminance(background);
        const double contrast = (std::max(textLight, backgroundLight) + 0.05) /
                                (std::min(textLight, backgroundLight) + 0.05);
        if (contrast < 4.5) {
            qCritical() << "Illegible dropdown row" << select->objectName() << row->property("text") << contrast;
            return false;
        }
    }
    return true;
}

static bool checkMouseMenu(QQuickWindow* window, QQuickItem* select, int option, const QString& screenshot)
{
    auto* popup = select->property("popup").value<QObject*>();
    if (!popup) return false;
    QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier, centerInWindow(select));
    QTest::qWait(240);
    if (!popup->property("visible").toBool()) {
        qCritical() << "Mouse did not open dropdown" << select->objectName();
        return false;
    }
    for (int index = 0; index < select->property("count").toInt(); ++index) {
        auto* hovered = menuItemAt(popup, index);
        if (!hovered) {
            auto* view = popup->property("contentItem").value<QQuickItem*>();
            qCritical() << "Could not find dropdown item" << select->objectName() << index
                        << "list size" << (view ? view->size() : QSizeF())
                        << "list count" << (view ? view->property("count") : QVariant())
                        << "content height" << (view ? view->property("contentHeight") : QVariant());
            if (!screenshot.isEmpty()) window->grabWindow().save(screenshot);
            return false;
        }
        QTest::mouseMove(window, centerInWindow(hovered));
        QTest::qWait(220);
        if (!checkMenuRows(select, popup, index)) {
            if (!screenshot.isEmpty()) window->grabWindow().save(screenshot);
            return false;
        }
        if (index == option && !screenshot.isEmpty() && !window->grabWindow().save(screenshot)) return false;
    }
    auto* chosen = menuItemAt(popup, option);
    if (!chosen) return false;
    QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier, centerInWindow(chosen));
    return !popup->property("visible").toBool() && select->property("currentIndex").toInt() == option;
}

static bool checkStreamingSettings(QQuickWindow* window, QObject* item, const QDir& directory)
{
    auto* appearance = item->findChild<QObject*>(QStringLiteral("workbenchAppearance"));
    auto* open = item->findChild<QQuickItem*>(QStringLiteral("workbenchOpenQuality"));
    auto* sheet = item->findChild<QObject*>(QStringLiteral("workbenchQuality"));
    auto* resolution = item->findChild<QQuickItem*>(QStringLiteral("workbenchResolution"));
    auto* rate = item->findChild<QQuickItem*>(QStringLiteral("workbenchFrameRate"));
    auto* bitrate = item->findChild<QQuickItem*>(QStringLiteral("workbenchBitrate"));
    auto* apply = item->findChild<QQuickItem*>(QStringLiteral("workbenchApplyQuality"));
    if (!appearance || !open || !sheet || !resolution || !rate || !bitrate || !apply) return false;

    const QStringList modes{QStringLiteral("dark"), QStringLiteral("light"), QStringLiteral("compact-contrast")};
    for (const QString& mode : modes) {
        const bool isDark = mode == QStringLiteral("dark");
        const bool compact = mode == QStringLiteral("compact-contrast");
        appearance->setProperty("followSystem", !isDark);
        appearance->setProperty("highContrast", compact);
        appearance->setProperty("solidSurfaces", compact);
        appearance->setProperty("textScale", compact ? 1.25 : 1.0);
        window->resize(compact ? QSize(720, 530) : QSize(1120, 690));
        QTest::qWait(250);
        if (item->property("dark").toBool() != isDark) return false;
        if (isDark && !window->grabWindow().save(directory.filePath(QStringLiteral("workbench-dark.png")))) return false;

        QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier, centerInWindow(open));
        QTest::qWait(260);
        if (!sheet->property("visible").toBool() || resolution->property("currentIndex").toInt() != 2 ||
            rate->property("currentIndex").toInt() != 1 || bitrate->property("value").toDouble() != 32.0) {
            qCritical() << "Streaming settings did not open at the 1440p60 default" << mode;
            return false;
        }
        if (isDark && !window->grabWindow().save(directory.filePath(QStringLiteral("settings-dark.png")))) return false;
        if (!checkMouseMenu(window, resolution, 1, directory.filePath(QStringLiteral("resolution-") + mode + QStringLiteral(".png"))) ||
            !checkMouseMenu(window, rate, 0, isDark ? directory.filePath(QStringLiteral("frame-rate-dark.png")) : QString())) {
            qCritical() << "Mouse navigation or dropdown contrast failed" << mode;
            return false;
        }
        QTest::keyClick(window, Qt::Key_Escape);
        if (sheet->property("visible").toBool()) return false;
        qInfo() << "Both streaming menus passed hover, contrast, and selection" << mode;
    }

    QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier, centerInWindow(open));
    QTest::qWait(240);
    if (!resolution->hasActiveFocus()) return false;
    QTest::keyClick(window, Qt::Key_Space);
    QTest::qWait(240);
    auto* popup = resolution->property("popup").value<QObject*>();
    if (!popup || !popup->property("visible").toBool()) return false;
    QTest::keyClick(window, Qt::Key_Up);
    QTest::qWait(220);
    if (!checkMenuRows(resolution, popup, 1)) return false;
    QTest::keyClick(window, Qt::Key_Return);
    if (popup->property("visible").toBool() || resolution->property("currentIndex").toInt() != 1) return false;
    QTest::keyClick(window, Qt::Key_Tab);
    if (!rate->hasActiveFocus()) return false;
    popup = rate->property("popup").value<QObject*>();
    QTest::keyClick(window, Qt::Key_Space);
    QTest::qWait(240);
    if (!popup || !popup->property("visible").toBool()) return false;
    QTest::keyClick(window, Qt::Key_Up);
    QTest::qWait(220);
    if (!checkMenuRows(rate, popup, 0)) return false;
    QTest::keyClick(window, Qt::Key_Escape);
    if (popup->property("visible").toBool() || !sheet->property("visible").toBool() ||
        rate->property("currentIndex").toInt() != 1) return false;
    QTest::keyClick(window, Qt::Key_Tab);
    if (!bitrate->hasActiveFocus()) return false;
    QTest::keyClick(window, Qt::Key_Left);
    if (bitrate->property("value").toDouble() != 31.5) return false;
    QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier, centerInWindow(apply));
    if (sheet->property("visible").toBool()) return false;
    QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier, centerInWindow(open));
    QTest::qWait(240);
    if (!sheet->property("visible").toBool() || resolution->property("currentIndex").toInt() != 1 ||
        rate->property("currentIndex").toInt() != 1 || bitrate->property("value").toDouble() != 31.5) return false;
    qInfo("Streaming settings passed keyboard focus, cancellation, and apply");
    return true;
}

static bool checkApplicationEntry(QQuickWindow* window, QObject* item, const QDir& directory)
{
    auto* appearance = item->findChild<QObject*>(QStringLiteral("workbenchAppearance"));
    auto* add = item->findChild<QObject*>(QStringLiteral("workbenchAddDevice"));
    auto* address = item->findChild<QObject*>(QStringLiteral("workbenchHostAddress"));
    auto* local = item->findChild<QObject*>(QStringLiteral("workbenchLocalAccess"));
    auto* ownAddress = item->findChild<QObject*>(QStringLiteral("localAccessAddress"));
    if (!appearance || !add || !address || !local || !ownAddress) return false;
    appearance->setProperty("followSystem",false);
    QTest::qWait(300);
    if (!window->grabWindow().save(directory.filePath(QStringLiteral("application.png")))) return false;
    if (!QMetaObject::invokeMethod(add,"open")) return false;
    QTest::qWait(300);
    if (!address->property("text").toString().isEmpty()) return false;
    address->setProperty("text",QStringLiteral("100.64.0.23"));
    if (address->property("text").toString() != QStringLiteral("100.64.0.23")) return false;
    if (!window->grabWindow().save(directory.filePath(QStringLiteral("manual-address.png")))) return false;
    address->setProperty("text",QString());
    QMetaObject::invokeMethod(add,"close");
    QMetaObject::invokeMethod(local,"open");
    QTest::qWait(3500);
    if (!ownAddress->property("text").toString().isEmpty()) return false;
    if (!window->grabWindow().save(directory.filePath(QStringLiteral("local-access.png")))) return false;
    QMetaObject::invokeMethod(local,"close");
    const QString remote = qEnvironmentVariable("JRC_WORKBENCH_VERIFY_REMOTE");
    if (!remote.isEmpty()) {
        QMetaObject::invokeMethod(add,"open");
        QTest::qWait(200);
        address->setProperty("text",remote);
        QMetaObject::invokeMethod(item,"addDevice");
        for (int attempt=0; attempt<50 && !item->property("hasDevice").toBool(); ++attempt) QTest::qWait(200);
        if (!item->property("hasDevice").toBool()) return false;
        auto* remove = item->findChild<QQuickItem*>(QStringLiteral("workbenchRemoveDevice"));
        auto* dialog = item->findChild<QObject*>(QStringLiteral("workbenchRemoveDeviceConfirm"));
        auto* confirm = item->findChild<QQuickItem*>(QStringLiteral("workbenchConfirmRemoveDevice"));
        if (!remove || !dialog || !confirm) return false;
        QTest::mouseClick(window,Qt::LeftButton,Qt::NoModifier,centerInWindow(remove));
        QTest::qWait(250);
        if (!dialog->property("visible").toBool()) return false;
        QMetaObject::invokeMethod(dialog,"close");
        if (!item->property("hasDevice").toBool()) return false;
        QTest::mouseClick(window,Qt::LeftButton,Qt::NoModifier,centerInWindow(remove));
        QTest::qWait(250);
        QTest::mouseClick(window,Qt::LeftButton,Qt::NoModifier,centerInWindow(confirm));
        QTest::qWait(250);
        if (item->property("hasDevice").toBool() || dialog->property("visible").toBool()) return false;
        qInfo("JavaRemote added the remote Windows device and removed its local saved entry after confirmation");
    }
    qInfo("JavaRemote native workbench accepts a manually entered remote address and shows local access in the same app");
    return true;
}

// Linked only into the verification build. It drives the same workbench entry point as the primary button.
void startWorkbenchProbe(QObject* root)
{
    const QString requested = qEnvironmentVariable("JRC_WORKBENCH_VERIFY_DIR");
    if (requested.isEmpty()) return;
    const QDir directory(requested);
    if (!directory.isAbsolute() || !directory.exists() ||
        !directory.dirName().startsWith(QStringLiteral("JavaRemote-workbench-qa-"))) {
        QCoreApplication::exit(1);
        return;
    }

    auto* window = qobject_cast<QQuickWindow*>(root);
    auto* item = window ? window->findChild<QObject*>(QStringLiteral("JavaRemoteWorkbench")) : nullptr;
    if (!item) {
        qCritical("The workbench did not load");
        QCoreApplication::exit(1);
        return;
    }

    if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_ENTRY")) {
        QTimer::singleShot(600, window, [window, item, directory] {
            QCoreApplication::exit(checkApplicationEntry(window,item,directory) ? 0 : 1);
        });
        return;
    }
    if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_SETTINGS")) {
        QGuiApplication::styleHints()->setColorScheme(Qt::ColorScheme::Light);
        QTimer::singleShot(600, window, [window, item, directory] {
            const bool passed = checkStreamingSettings(window, item, directory);
            if (!passed) qCritical("Streaming settings verification failed");
            QCoreApplication::exit(passed ? 0 : 1);
        });
        return;
    }

    if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_RECONNECT")) {
        qInfo("Starting the disposable Workbench stream check");
        const bool verifyDisplaySwitch=qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_DISPLAY_SWITCH");
        const bool verifyDisplayReconnect=qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_DISPLAY_RECONNECT");
        auto* timer = new QTimer(window);
        timer->setInterval(250);
        QObject::connect(timer, &QTimer::timeout, item, [item, timer, directory, verifyDisplaySwitch, verifyDisplayReconnect,
                         step = 0, switchNumber = 1, lastState = QString()]() mutable {
            auto selected = item->property("selection");
            const auto device = selected.metaType() == QMetaType::fromType<QJSValue>()
                    ? selected.value<QJSValue>().toVariant().toMap() : selected.toMap();
            const QString address = QStringLiteral("127.0.0.1:54989");
            const bool online = device.value("online").toBool();
            const bool paired = device.value("paired").toBool();
            if (step == 2) {
                const QString state = item->property("notice").toString();
                if (state != lastState) {
                    qInfo().noquote() << "Waiting for the newly added loopback host" << state;
                    lastState = state;
                }
            }
            const auto fail = [](const char* reason) {
                qCritical("%s", reason);
                QCoreApplication::exit(1);
            };
            if (online && device.value("address").toString() != address) {
                fail("The verification build accepts only its disposable loopback host");
            } else if (step == 0) {
                auto* addDevice = item->findChild<QObject*>(QStringLiteral("workbenchAddDevice"));
                if (!device.isEmpty() || !addDevice || !QMetaObject::invokeMethod(addDevice, "open")) {
                    fail("Could not open Add Device from a fresh Workbench profile");
                }
                ++step;
            } else if (step == 1) {
                auto* addressField = item->findChild<QObject*>(QStringLiteral("workbenchHostAddress"));
                if (!addressField || !addressField->setProperty("text", address) ||
                    !QMetaObject::invokeMethod(item, "addDevice")) {
                    fail("Could not add the host from a fresh workbench profile");
                }
                qInfo().noquote() << "Add Device response" << item->property("notice").toString();
                ++step;
            } else if (step == 2 && online && !paired) {
                QMetaObject::invokeMethod(item, "pairDevice");
                const QByteArray pin = item->property("pairingCode").toString().toLatin1();
                QSaveFile request(directory.filePath(QStringLiteral("pair.pin")));
                if (pin.size() != 4 || !request.open(QIODevice::WriteOnly) || request.write(pin) != pin.size() || !request.commit()) {
                    fail("Could not hand off the one-time pairing code to the host fixture");
                }
                ++step;
            } else if (step == 3 && paired && item->property("pairingId").toString().isEmpty()) {
                auto* quality = item->findChild<QObject*>(QStringLiteral("workbenchQuality"));
                if (!quality || !QMetaObject::invokeMethod(quality, "open")) fail("Could not open streaming settings");
                ++step;
            } else if (step == 4 && paired) {
                if (!applyVerificationQuality(item) ||
                    !QMetaObject::invokeMethod(item, "launchDesktop", Q_ARG(QVariant, QVariant(false)))) {
                    fail("Could not apply quality settings and start the normal workbench session");
                }
                ++step;
            } else if (step == 5 && verifyDisplaySwitch) {
                const auto request=directory.filePath(QStringLiteral("switch-connect-%1.request").arg(switchNumber));
                if (online && paired && !item->property("connecting").toBool() &&
                    !item->property("reconnecting").toBool() && QFile::exists(request)) {
                    if (!QMetaObject::invokeMethod(item,"launchDesktop",Q_ARG(QVariant,QVariant(false)))) {
                        fail("Could not reconnect with the original paired profile after a display switch");
                    }
                    ++switchNumber;
                }
            } else if (step == 5 && verifyDisplayReconnect) {
                if (QFile::exists(directory.filePath(QStringLiteral("check-normal-stop.request"))) &&
                    item->property("notice").toString() == QStringLiteral("会话已断开，可以重新连接。") &&
                    !item->property("reconnecting").toBool() && !item->property("connecting").toBool()) {
                    qInfo("JavaRemote ended normally and stayed on the device list");
                    timer->stop();
                }
            } else if (step == 5) {
                timer->stop();
            }
        });
        timer->start();
        return;
    }

    auto* timer = new QTimer(window);
    timer->setInterval(600);
    const QStringList labels = {
        QStringLiteral("light"), QStringLiteral("dark"), QStringLiteral("compact-contrast")
    };
    QGuiApplication::styleHints()->setColorScheme(Qt::ColorScheme::Light);
    auto* settings = window->findChild<QObject*>(QStringLiteral("workbenchAppearance"));
    if (settings) settings->setProperty("followSystem", true);
    window->resize(1120, 690);
    QObject::connect(timer, &QTimer::timeout, window, [window, timer, directory, labels, step = 0]() mutable {
        const QImage frame = window->grabWindow();
        if (frame.isNull() || !frame.save(directory.filePath(labels.at(step) + QStringLiteral(".png")))) {
            qCritical("Could not verify the rendered workbench");
            QCoreApplication::exit(1);
            return;
        }
        qInfo().noquote() << "Rendered workbench" << labels.at(step) << frame.size();
        ++step;
        if (step == labels.size()) {
            timer->stop();
            QCoreApplication::quit();
        } else if (step == 1) {
            QGuiApplication::styleHints()->setColorScheme(Qt::ColorScheme::Dark);
        } else {
            QGuiApplication::styleHints()->setColorScheme(Qt::ColorScheme::Light);
            window->resize(720, 530);
            auto* settings = window->findChild<QObject*>(QStringLiteral("workbenchAppearance"));
            if (!settings || !settings->setProperty("highContrast", true) ||
                !settings->setProperty("solidSurfaces", true) || !settings->setProperty("textScale", 1.25)) {
                qCritical("Could not set accessibility preferences for the visual check");
                QCoreApplication::exit(1);
            }
        }
    });
    timer->start();
}
