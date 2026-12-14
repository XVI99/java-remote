#include <QColor>
#include <QCoreApplication>
#include <QDebug>
#include <QDir>
#include <QElapsedTimer>
#include <QDateTime>
#include <QGuiApplication>
#include <QImage>
#include <QJSValue>
#include <QQuickItem>
#include <QQuickWindow>
#include <QSaveFile>
#include <QSignalSpy>
#include <QStringList>
#include <QStyleHints>
#include <QTest>
#include <QTimer>
#include <QVariant>
#include "LocalAccess.hpp"
#include "WorkbenchTray.hpp"
#include "RecoveryClock.hpp"
#include <shellapi.h>
#include "PeerServices.hpp"
#include "WorkbenchClipboardProbe.hpp"
#include "RemoteSession.hpp"
#include "StreamPolicy.hpp"
bool verifyLiveDisplayGroups(QObject* item, const QVariantList& displays);
#include "backend/identitymanager.h"

#include <algorithm>
#include <cmath>

// Exercise the production QML actions on a live, private watch-only session.
// A reconnect (even an automatic one) must fail the test.
namespace {
struct FormatSelection { int height, fps; };
constexpr FormatSelection formatPlan[] = {
    {720,30}, {1080,30}, {1080,60}, {720,90}, {720,144}, {1440,60}
};
constexpr int formatSteps = int(sizeof(formatPlan)/sizeof(formatPlan[0]))*2;

bool selectLiveQuality(int index, bool change) {
    for (auto* window : QGuiApplication::allWindows()) {
        if (window->objectName() != QStringLiteral("JavaRemoteViewer") || !window->isVisible()) continue;
        auto* popup = window->findChild<QObject*>("remoteControlCenter");
        auto* resolution = window->findChild<QObject*>("remoteResolution");
        auto* frameRate = window->findChild<QObject*>("remoteFrameRate");
        auto* reconnect = window->findChild<QObject*>("remoteApplyQuality");
        if (!popup || !resolution || !frameRate || !reconnect) return false;
        if (change && !index && !QMetaObject::invokeMethod(window,"showQuality")) return false;
        if (!popup->property("visible").toBool() || reconnect->property("visible").toBool()) return false;
        const auto [height,fps] = formatPlan[index];
        const int h = QList<int>{720,1080,1440}.indexOf(height);
        const int f = QList<int>{30,60,90,144}.indexOf(fps);
        const auto select = [](QObject* item, int value) {
            return item->property("currentIndex").toInt() == value ||
                (item->setProperty("currentIndex",value) && QMetaObject::invokeMethod(item,"activated",Q_ARG(int,value)));
        };
        if (change) {
            // Burst on the first step to check that the latest selection wins.
            if (!index && (!select(resolution,1) || !select(resolution,2))) return false;
            return select(resolution,h) && select(frameRate,f) && !reconnect->property("visible").toBool();
        }
        return resolution->property("currentIndex").toInt()==h && frameRate->property("currentIndex").toInt()==f;
    }
    return false;
}
}

// A separate process joins a fresh noninteractive window station before Qt starts.
// Never empty or write the interactive user's clipboard, even if isolation is unavailable.
int checkPrivateClipboard() {
    const auto name = QString("JavaRemote-Clipboard-QA-%1-%2").arg(GetCurrentProcessId()).arg(GetTickCount64()).toStdWString();
    const auto station = CreateWindowStationW(name.c_str(),0,WINSTA_ALL_ACCESS,nullptr);
    const bool isolated = station && SetProcessWindowStation(station);
    if (isolated) {
        wchar_t actual[256]{};
        DWORD length = 0;
        if (!GetUserObjectInformationW(GetProcessWindowStation(),UOI_NAME,actual,sizeof(actual),&length) ||
            name != actual) return 11;
        auto desktop = CreateDesktopW(L"Private",nullptr,nullptr,0,GENERIC_ALL,nullptr);
        if (!desktop || !SetThreadDesktop(desktop)) return 12;
    }
    HWND edit = CreateWindowExW(0,L"EDIT",L"",WS_POPUP|ES_MULTILINE|ES_AUTOHSCROLL|ES_AUTOVSCROLL,
                                0,0,600,400,nullptr,nullptr,GetModuleHandleW(nullptr),nullptr);
    if (!edit) return 13;
    const std::wstring line=L"中文\U0001f680\r\nplain text\t";
    const auto units = line.size() * 400000;
    const auto bytes = (units+1)*sizeof(wchar_t);
    void* memory = GlobalAlloc(GMEM_MOVEABLE,bytes);
    auto* raw = static_cast<char*>(GlobalLock(memory));
    if (!raw) return 14;
    for (DWORD offset=0,count=0;offset<bytes;offset+=count)
        if (!ReadFile(GetStdHandle(STD_INPUT_HANDLE),raw+offset,DWORD(bytes-offset),&count,nullptr) || !count) return 15;
    if (!isolated) {
        // Some Windows sessions disallow creating window stations. Check a private
        // EDIT control in that case, and report the OS clipboard test as skipped.
        SendMessageW(edit,EM_SETLIMITTEXT,0x7ffffffe,0);
        SendMessageW(edit,EM_REPLACESEL,FALSE,reinterpret_cast<LPARAM>(raw));
        std::wstring copy(units+1,L' ');
        const bool exact = GetWindowTextW(edit,copy.data(),int(copy.size()))==int(units)
                && std::memcmp(copy.data(),raw,bytes)==0;
        GlobalUnlock(memory);
        GlobalFree(memory);
        DestroyWindow(edit);
        return exact ? 77 : 22;
    }
    GlobalUnlock(memory);
    const auto current = GetClipboardSequenceNumber();
    if (PeerServices::publishText(edit,current+1,memory)!=PeerServices::WriteResult::Superseded || !memory) return 16;
    if (PeerServices::publishText(edit,current,memory)!=PeerServices::WriteResult::Committed || memory) return 17;
    SendMessageW(edit,EM_SETLIMITTEXT,0x7ffffffe,0);
    SendMessageW(edit,WM_PASTE,0,0);
    if (GetWindowTextLengthW(edit)!=int(units)) return 18;
    SendMessageW(edit,EM_SETSEL,0,-1);
    SendMessageW(edit,WM_COPY,0,0);
    if (!OpenClipboard(edit)) return 19;
    auto handle = GetClipboardData(CF_UNICODETEXT);
    auto* value = static_cast<const wchar_t*>(GlobalLock(handle));
    if (!value || GlobalSize(handle)<bytes || value[units]!=0) return 20;
    for (size_t i=0;i<units;i+=line.size()) if (std::memcmp(value+i,line.data(),line.size()*2)) return 21;
    GlobalUnlock(handle);
    CloseClipboard();
    DestroyWindow(edit);
    return 0;
}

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
    auto* automatic = item->findChild<QQuickItem*>(QStringLiteral("workbenchAutoRate"));
    if (!appearance || !open || !sheet || !resolution || !rate || !bitrate || !apply || !automatic) return false;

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
            rate->property("currentIndex").toInt() != 1 || bitrate->property("value").toDouble() != 40.0 ||
            !automatic->property("checked").toBool() || bitrate->isEnabled()) {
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
    if (!automatic->hasActiveFocus()) return false;
    QTest::keyClick(window, Qt::Key_Space);
    if (automatic->property("checked").toBool() || !bitrate->isEnabled()) return false;
    QTest::keyClick(window, Qt::Key_Backtab, Qt::ShiftModifier);
    if (!bitrate->hasActiveFocus()) return false;
    QTest::keyClick(window, Qt::Key_Left);
    if (bitrate->property("value").toDouble() != 39.5) return false;
    QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier, centerInWindow(apply));
    if (sheet->property("visible").toBool()) return false;
    QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier, centerInWindow(open));
    QTest::qWait(240);
    if (!sheet->property("visible").toBool() || resolution->property("currentIndex").toInt() != 1 ||
        rate->property("currentIndex").toInt() != 1 || bitrate->property("value").toDouble() != 39.5) return false;
    if (automatic->property("checked").toBool() || !bitrate->isEnabled()) return false;
    qInfo("Streaming settings passed automatic default, manual override, keyboard focus, cancellation and apply");
    return true;
}

static bool checkCloseConfirmation(QQuickWindow* window, QObject* item, const QDir& directory)
{
    auto* sheet = item->findChild<QObject*>(QStringLiteral("workbenchExitConfirm"));
    auto* keep = item->findChild<QQuickItem*>(QStringLiteral("workbenchKeepUsing"));
    auto* minimize = item->findChild<QQuickItem*>(QStringLiteral("workbenchMinimize"));
    auto* exit = item->findChild<QQuickItem*>(QStringLiteral("workbenchConfirmExit"));
    auto* appearance = item->findChild<QObject*>(QStringLiteral("workbenchAppearance"));
    auto* quality = item->findChild<QObject*>(QStringLiteral("workbenchQuality"));
    if (!sheet || !keep || !minimize || !exit || !appearance || !quality) return false;
    QGuiApplication::setQuitOnLastWindowClosed(false);
    QGuiApplication::styleHints()->setColorScheme(Qt::ColorScheme::Light);

    for (const QString& mode : {QStringLiteral("dark"), QStringLiteral("light"), QStringLiteral("compact")}) {
        qInfo().noquote() << "Checking close confirmation" << mode;
        appearance->setProperty("followSystem", mode != QStringLiteral("dark"));
        appearance->setProperty("highContrast", mode == QStringLiteral("compact"));
        appearance->setProperty("textScale", mode == QStringLiteral("compact") ? 1.25 : 1.0);
        window->resize(mode == QStringLiteral("compact") ? QSize(720, 530) : QSize(1120, 690));
        QTest::qWait(250);
        if (window->close()) return false;
        QTest::qWait(250);
        if (!window->isVisible() || !sheet->property("visible").toBool() || !keep->hasActiveFocus() ||
            window->property("workbenchExitApproved").toBool()) return false;
        if (!window->grabWindow().save(directory.filePath(QStringLiteral("close-") + mode + QStringLiteral(".png")))) return false;
        // Repeated close requests must retain one dialog and the safe default.
        if (window->close()) return false;
        QTest::keyClick(window, Qt::Key_Return);
        QTest::qWait(250);
        if (sheet->property("visible").toBool() || !window->isVisible() ||
            window->property("workbenchExitApproved").toBool()) {
            qCritical("Return did not dismiss the safe default");
            return false;
        }

        if (window->close()) return false;
        QTest::qWait(250);
        QTest::keyClick(window, Qt::Key_Escape);
        QTest::qWait(250);
        if (sheet->property("visible").toBool() || !window->isVisible()) return false;

        if (window->close()) return false;
        QTest::qWait(250);
        QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier, centerInWindow(keep));
        QTest::qWait(250);
        if (sheet->property("visible").toBool() || !window->isVisible()) return false;
    }

    // Closing while another sheet is open must still request confirmation.
    qInfo("Checking minimize while settings are open");
    QMetaObject::invokeMethod(quality, "open");
    QTest::qWait(250);
    if (window->close()) return false;
    QTest::qWait(250);
    qInfo("Checking explicit exit");
    if (!sheet->property("visible").toBool()) return false;
    QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier, centerInWindow(minimize));
    QTest::qWait(300);
    if (sheet->property("visible").toBool() || !window->isVisible() ||
        !(window->windowStates() & Qt::WindowMinimized) || window->property("workbenchExitApproved").toBool()) return false;
    window->showNormal();
    QMetaObject::invokeMethod(quality, "close");
    QTest::qWait(250);
    if (window->close()) return false;
    QTest::qWait(250);
    QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier, centerInWindow(exit));
    QTest::qWait(250);
    if (window->isVisible() || !window->property("workbenchExitApproved").toBool()) return false;
    qInfo("Close confirmation passed safe keyboard default, repeated close, cancel, minimize, and explicit exit");
    return true;
}

static bool checkSessionRecovery()
{
    RecoveryClock clock;
    QSignalSpy probes(&clock, &RecoveryClock::probe), expired(&clock, &RecoveryClock::expired);
    clock.waitForHost(true);
    if (!clock.active() || clock.verificationDelay()!=500) return false;
    QTest::qWait(700);
    if (probes.size()!=1) return false;
    int token = probes.last().first().toInt();
    for (int i=0; i<12; ++i) {
        if (!clock.accepts(token)) return false;
        clock.defer(token);
        if (clock.accepts(token) || clock.verificationDelay()>10000) return false;
        clock.verificationTick();
        token=probes.last().first().toInt();
    }
    // Simulate a lost network callback. It must never claim the next attempt.
    clock.verificationTick();
    if (clock.accepts(token) || clock.claim(token) || !clock.active()) return false;
    clock.networkAvailable();
    if (clock.verificationDelay()!=150) return false;
    clock.verificationTick();
    token=probes.last().first().toInt();
    clock.cancel();
    if (clock.claim(token) || clock.active()) return false;
    clock.waitForHost(true);
    for (int i=0;i<6;++i) {
        clock.verificationTick();
        const int next=probes.last().first().toInt();
        if (clock.claim(token) || !clock.claim(next) || clock.claim(next)) return false;
        clock.waitForHost(false);
    }
    if (clock.active() || expired.count()!=1) return false;
    clock.waitForHost(true);
    clock.verificationTick();
    clock.verificationExpire();
    clock.verificationTick();
    if (clock.active() || expired.count()!=2) return false;
    qInfo("PASS recovery timer, bounded backoff, wake, stale callbacks, relaunch budget and expiration");
    return true;
}

static bool checkApplicationEntry(QQuickWindow* window, QObject* item, const QDir& directory)
{
    if (!checkSessionRecovery()) return false;
    auto* appearance=item->findChild<QObject*>(QStringLiteral("workbenchAppearance"));
    auto* login=item->findChild<QQuickItem*>(QStringLiteral("workbenchLogin"));
    auto* name=item->findChild<QObject*>(QStringLiteral("workbenchUsername"));
    auto* password=item->findChild<QObject*>(QStringLiteral("workbenchPassword"));
    auto* submit=item->findChild<QObject*>(QStringLiteral("workbenchLoginSubmit"));
    auto* access=item->findChild<QObject*>(QStringLiteral("workbenchAccount"));
    auto* add=item->findChild<QObject*>(QStringLiteral("workbenchAddDevice"));
    auto* address=item->findChild<QObject*>(QStringLiteral("workbenchHostAddress"));
    if(!appearance||!login||!name||!password||!submit||!access||!add||!address||!login->isVisible())return false;
    appearance->setProperty("followSystem",false);
    for(const auto compact:{false,true}){
        window->resize(compact?QSize(720,530):QSize(1120,690));
        QTest::qWait(300);
        if(!window->grabWindow().save(directory.filePath(compact?QStringLiteral("login-compact.png"):QStringLiteral("login.png"))))return false;
    }
    name->setProperty("text",QStringLiteral("fixture-account"));
    password->setProperty("text",QStringLiteral("synthetic-password"));
    QTest::qWait(100);
    if(!submit->property("enabled").toBool()||!QMetaObject::invokeMethod(submit,"clicked"))return false;
    QTest::qWait(250);
    if(login->isVisible()||!password->property("text").toString().isEmpty()||
            !access->property("state").toMap().value("loggedIn").toBool())return false;
    if(!item->property("hasDevice").toBool())return false;
    auto* local=qobject_cast<LocalAccess*>(access);
    auto* status=item->findChild<QObject*>("workbenchAvailability");
    auto* connectButton=item->findChild<QQuickItem*>("workbenchStartControl");
    if(!local||!status||!connectButton)return false;
    const auto selected=item->property("selectedId").toString();
    // Prevent native discovery of the synthetic device, even when marked verified.
    item->setProperty("discoveredAddresses",QVariantMap{{selected,QDateTime::currentMSecsSinceEpoch()}});
    local->verificationReadiness(false,true);
    QTest::qWait(100);
    if(!connectButton->isEnabled() || connectButton->property("text").toString()!=QStringLiteral("开始控制") ||
       !item->property("canStart").toBool())return false;
    window->grabWindow().save(directory.filePath(QStringLiteral("local-unavailable.png")));
    local->verificationReadiness(true,true,false);
    QTest::qWait(60);
    if(connectButton->isEnabled() || !item->property("hostUnavailable").toBool() ||
       connectButton->property("text").toString()!=QStringLiteral("暂不可控"))return false;
    local->verificationReadiness(true,false);
    if(!item->property("checkingPeer").toBool()||connectButton->isEnabled())return false;
    local->verificationReadiness(true,true);
    if(!connectButton->isEnabled()||item->property("selectedId").toString()!=selected||
       connectButton->property("text").toString()!=QStringLiteral("开始控制"))return false;
    qInfo("PASS outgoing access independent of local hosting, first account sync and authenticated recovery");
    auto* openFiles=item->findChild<QQuickItem*>("workbenchOpenTransfers");
    auto* files=item->findChild<QQuickWindow*>("workbenchTransfers");
    if(!files||!openFiles||!openFiles->isVisible()||!QMetaObject::invokeMethod(openFiles,"clicked"))return false;
    QTest::qWait(250);
    auto* picker=files->findChild<QQuickItem*>("transferPickFolder");
    if(!files->isVisible()||!picker||!picker->isEnabled()||
       files->property("destination").toString()!=QStringLiteral("100.64.0.23"))return false;
    if(!files->grabWindow().save(directory.filePath(QStringLiteral("file-transfers.png"))))return false;
    files->close();
    qInfo("PASS standalone file transfers target authenticated device without opening a viewer");
    QGuiApplication::styleHints()->setColorScheme(Qt::ColorScheme::Light);
    for (const auto& mode : {QStringLiteral("compact"),QStringLiteral("dark"),QStringLiteral("light")}) {
        appearance->setProperty("followSystem", mode == QStringLiteral("light"));
        window->resize(mode == QStringLiteral("compact") ? QSize(720,530) : QSize(1120,690));
        QTest::qWait(260);
        if(!window->grabWindow().save(directory.filePath(QStringLiteral("device-")+mode+QStringLiteral(".png"))))return false;
    }
    auto* remove=item->findChild<QObject*>(QStringLiteral("workbenchRemoveDevice"));
    auto* confirm=item->findChild<QObject*>(QStringLiteral("workbenchConfirmRemoveDevice"));
    if(!remove||!confirm||!QMetaObject::invokeMethod(remove,"clicked"))return false;
    QTest::qWait(100);
    if(!QMetaObject::invokeMethod(confirm,"clicked"))return false;
    QTest::qWait(100);
    if(item->property("hasDevice").toBool())return false;
    if(!QMetaObject::invokeMethod(add,"open"))return false;
    QTest::qWait(150);
    if(!address->property("text").toString().isEmpty())return false;
    address->setProperty("text",QStringLiteral("100.64.0.23"));
    if(!window->grabWindow().save(directory.filePath(QStringLiteral("manual-address.png"))))return false;
    QMetaObject::invokeMethod(add,"close");
    if(item->findChild<QObject*>(QStringLiteral("workbenchPairing")))return false;
    qInfo("Account UI passed first login, password clearing, compact layout, manual address and absence of PIN screen (synthetic transport)");
    return true;
}

// Linked only into the verification build. It drives the same workbench entry point as the primary button.
bool checkWorkbenchWindows(QQuickWindow* main, QObject* item, const QString& directory);
static bool checkWorkbenchTray(QQuickWindow* window, QObject* item, bool realShell)
{
    auto* tray = item->findChild<WorkbenchTray*>("workbenchTray");
    auto* sheet = item->findChild<QObject*>("workbenchExitConfirm");
    const auto hwnd = FindWindowW(L"giantsRemote.Workbench.Verify.v1", nullptr);
    DWORD pid = 0;
    if (!tray || !sheet || !hwnd || !GetWindowThreadProcessId(hwnd, &pid) || pid != GetCurrentProcessId()) return false;
    auto hidden = [&] {
        QTest::qWait(85);
        return !window->isVisible() && !IsWindowVisible(HWND(window->winId())) &&
               !QGuiApplication::quitOnLastWindowClosed() && !sheet->property("visible").toBool() &&
               !window->property("workbenchExitApproved").toBool();
    };
    auto visible = [&] {
        QTest::qWait(140);
        return window->isVisible() && IsWindowVisible(HWND(window->winId())) &&
               window->windowState() != Qt::WindowMinimized && !sheet->property("visible").toBool();
    };
    auto icon = [&](int event) { SendMessageW(hwnd, WM_APP + 71, 0, MAKELPARAM(event, 1)); };
    if (!visible()) return false;
    const auto show = RegisterWindowMessageW(L"giantsRemote.ShowWorkbench.v1");
    const auto created = RegisterWindowMessageW(L"TaskbarCreated");
    qInfo() << "Viewer QA: tray starting, native registration" << realShell;
    if (window->close() || !hidden()) return false;
    // Closing an independent viewer must not exit a hidden workbench.
    QWindow extra;
    extra.show();
    QTest::qWait(70);
    if (!extra.close() || !hidden()) return false;
    auto* access=item->findChild<LocalAccess*>("workbenchAccount");
    if (!access) return false;
    const int before=access->verificationPolls;
    QElapsedTimer timer;
    timer.start();
    while (access->verificationPolls == before && timer.elapsed() < 2800) QTest::qWait(50);
    if (access->verificationPolls == before || !hidden()) return false;
    qInfo("Viewer QA: status poll continued with all windows hidden");
    // Target this isolated verification window only. No system sleep or broadcast.
    QSignalSpy wake(tray, &WorkbenchTray::resumed);
    if (SendMessageW(hwnd, WM_POWERBROADCAST, PBT_APMRESUMEAUTOMATIC, 0) != TRUE ||
        (wake.isEmpty() && !wake.wait(500)) || wake.count()!=1 || !hidden()) return false;
    qInfo("PASS simulated Windows resume notification while minimized to tray");
    icon(NIN_SELECT);
    if (!visible()) return false;
    qInfo("Viewer QA: tray single click passed");
    window->showMinimized();
    QTest::qWait(85);
    // Taskbar Close issues SC_CLOSE even when the window is minimized.
    SendMessageW(HWND(window->winId()), WM_SYSCOMMAND, SC_CLOSE, 0);
    if (!hidden() || SendMessageW(hwnd, show, 0, 0) != 1 || !visible()) return false;
    qInfo("Viewer QA: taskbar close and second launch passed");
    window->showMaximized();
    QTest::qWait(120);
    if (window->close() || !hidden()) return false;
    icon(WM_CONTEXTMENU);
    if (!visible() || window->windowState() != Qt::WindowMaximized) return false;
    if (!realShell) {
        if (window->close() || !hidden()) return false;
        SendMessageW(hwnd, created, 0, 0);
        if (!hidden()) return false;
        icon(NIN_KEYSELECT);
        if (!visible() || window->close() || !hidden()) return false;
        qputenv("JRC_WORKBENCH_VERIFY_NO_SHELL", "1");
        SendMessageW(hwnd, created, 0, 0);
        if (!visible()) return false;
        qunsetenv("JRC_WORKBENCH_VERIFY_NO_SHELL");
        qInfo("Viewer QA: Explorer restart, keyboard selection and shell failure fallback passed");
    }
    if (window->close() || !hidden()) return false;
    qputenv("JRC_WORKBENCH_VERIFY_TRAY_MENU", "-1");
    icon(WM_CONTEXTMENU);
    QTest::qWait(110);
    return window->property("workbenchExitApproved").toBool() && !window->isVisible();
}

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
        QTimer::singleShot(0,[]{ QCoreApplication::exit(1); });
        return;
    }

    qInfo()<<"Viewer QA: DPR"<<window->devicePixelRatio();
    if(qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_FILE_PROOF")) {
        FileControlProof proof;
        QVariantMap original{{"action","browse"},{"side","remote"},{"target","fixture"}};
        QVariantMap command = original;
        proof.update({{"fixture",QString(64,QLatin1Char('a'))}});
        proof.attach(command);
        const uint first = proof.versions().value("fixture").toUInt();
        proof.update({{"fixture",QString(64,QLatin1Char('a'))},{"other",QString(64,QLatin1Char('c'))}});
        const bool unchanged = first && proof.versions().value("fixture").toUInt()==first &&
                               proof.versions().value("other").toUInt()!=first;
        proof.update({{"fixture",QString(64,QLatin1Char('b'))},{"bogus",QStringLiteral("incomplete")}});
        QVariantMap rotated = original;
        proof.attach(rotated);
        const uint second = proof.versions().value("fixture").toUInt();
        const bool changed = second && second!=first && !proof.versions().contains("bogus") &&
                             rotated.contains("controlProof") && rotated.value("controlProof")!=command.value("controlProof");
        QVariantMap expired = original,local = original;
        local.insert("side","local");
        proof.attach(local);
        proof.update({});
        proof.attach(expired);
        const bool reset = proof.versions().isEmpty();
        proof.update({{"fixture",QString(64,QLatin1Char('b'))}});
        bool passed = unchanged && changed && reset && proof.versions().value("fixture").toUInt()!=second &&
            command.contains("controlPem") && command.contains("controlProof") &&
            !expired.contains("controlProof") && !local.contains("controlProof") &&
            FileControlProof::sign(QByteArrayLiteral("invalid")).isEmpty();
        QSaveFile out(directory.filePath(QStringLiteral("test-proof.json")));
        auto bytes = QJsonDocument(QJsonObject::fromVariantMap(command)).toJson(QJsonDocument::Compact);
        passed = passed && out.open(QIODevice::WriteOnly) && out.write(bytes)==bytes.size() && out.commit();
        qInfo(passed ? "PASS native file credential handoff and expiration" : "Failed native file credential handoff");
        QTimer::singleShot(0,[passed]{ QCoreApplication::exit(passed ? 0 : 1); });
        return;
    }
    if(qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_CLIPBOARD")) {
        QSaveFile certificate(directory.filePath(QStringLiteral("client.crt")));
        const auto pem=IdentityManager::get()->getCertificate();
        if(!certificate.open(QIODevice::WriteOnly)||certificate.write(pem)!=pem.size()||!certificate.commit()){QCoreApplication::exit(1);return;}
        auto* wait=new QTimer(window);wait->setInterval(100);
        QObject::connect(wait,&QTimer::timeout,window,[wait,directory]{
            QFile portFile(directory.filePath(QStringLiteral("port.txt")));if(!portFile.open(QIODevice::ReadOnly))return;
            bool valid=false;const int port=portFile.readAll().trimmed().toInt(&valid);if(!valid||port<1029||port>65514){QCoreApplication::exit(1);return;}
            wait->stop();
            bool passed=PeerServices::verificationClipboard(directory.filePath(QStringLiteral("server.crt")),port,true);
            passed=passed&&verifyClipboardBundle(directory.filePath(QStringLiteral("server.crt")),port,true);
            passed=passed&&verifyClipboardBundle(directory.filePath(QStringLiteral("client.crt")),port,false);
            if (passed) qInfo("PASS v2 pinned HTTPS mixed text, HTML, RTF, PNG upload + download, stale revision, wrong identity");
            QFile mode(directory.filePath(QStringLiteral("malformed")));if(!mode.open(QIODevice::WriteOnly)){QCoreApplication::exit(1);return;}mode.close();
            passed=passed&&PeerServices::verificationClipboard(directory.filePath(QStringLiteral("server.crt")),port,false);
            passed=passed&&PeerServices::verificationClipboard(directory.filePath(QStringLiteral("client.crt")),port,false);
            qInfo(passed?"PASS real pinned/mutually authenticated HTTPS clipboard client: 13.6 MB Unicode/emoji/newline text reconstructed without truncation; malformed transfer rejected; interactive clipboard untouched":"HTTPS clipboard verification failed");
            QCoreApplication::exit(passed?0:1);
        });wait->start();return;
    }
    if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_LOOPBACK")) {
        auto* session = item->findChild<RemoteSession*>("workbenchRemoteSession");
        auto* services = item->findChild<PeerServices*>();
        auto* watch = item->findChild<QObject*>("workbenchStartWatching");
        auto* automatic = item->findChild<QObject*>("workbenchAutoRate");
        if (!session || !services || !watch || !automatic || !automatic->setProperty("checked",true) ||
            !applyVerificationQuality(item) || !QMetaObject::invokeMethod(watch,"clicked")) {
            qCritical("Fixture could not start watch mode");
            QTimer::singleShot(0, []{ QCoreApplication::exit(1); }); return;
        }
        const auto connections = std::make_shared<QSignalSpy>(session,&RemoteSession::connectionStarted);
        auto* timer = new QTimer(window);
        timer->setInterval(500);
        QObject::connect(timer,&QTimer::timeout,item,[item,timer,session,services,connections,elapsed=0,media=0,initial=0,minimum=0,clock=QElapsedTimer{},
                                           baseline=quint64(0),passed=false,stopping=false,formatStep=0,minRatio=1000,maxLoss=0,earlyRate=0,lateFrames=quint64(0),lateClock=QElapsedTimer{},
                                           formatEpoch=QString(),switchAt=0,lastFrames=quint64(0)]() mutable {
            elapsed += 500;
            if (stopping) {
                if (!session->running()) QCoreApplication::exit(passed?0:1);
                return;
            }
            if (session->connected() && session->frames()->available() && !session->controlMode()) {
                if (!clock.isValid()) { baseline = session->frames()->receivedFrames(); clock.start(); }
                media += 500;
                const int rate = services->encoderKbps();
                const auto transport=session->metrics();
                const int currentRatio=transport.value("ratePermille",1000).toInt();
                minRatio=qMin(minRatio,currentRatio);
                maxLoss=qMax(maxLoss,transport.value("loss").toInt());
                if (media<=7500) earlyRate=qMax(earlyRate,rate);
                if (media>=20500 && !lateClock.isValid()){
                    lateFrames=session->frames()->receivedFrames();
                    lateClock.start();
                }
                if (rate>0) {
                    if (!initial) minimum = initial = rate;
                    minimum = std::min(minimum, rate);
                }
                if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_LIVE_FORMAT")) {
                    const auto status = services->liveFormat();
                    const QString epoch = status.value("epoch").toString();
                    if (formatEpoch.isEmpty()) formatEpoch = epoch;
                    const int index = formatStep / 2;
                    bool ok = epoch == formatEpoch && connections->size() <= 1;
                    if (ok && formatStep < formatSteps && media >= 3000 && !epoch.isEmpty()) {
                        const auto [h,fps] = formatPlan[index];
                        if (formatStep % 2 == 0 && media-switchAt >= 3000) {
                            if (index) qInfo()<<"Loopback stable sample"<<session->frames()->referenceSize()
                                              <<"fps"<<session->frames()->receivedFps();
                            ok = !services->setVideoFormat(2160,60,session->activeScreen()) &&
                                 selectLiveQuality(index,true);
                            switchAt=media;
                            lastFrames=session->frames()->receivedFrames();
                            ++formatStep;
                        } else if (formatStep % 2 && !status.value("pending").toBool() &&
                                   session->frames()->referenceSize()==QSize(h*16/9,h) &&
                                   status.value("actualFps").toInt()==fps &&
                                   session->frames()->receivedFrames() > lastFrames+8) {
                            ok = selectLiveQuality(index,false);
                            qInfo()<<"Loopback format confirmed"<<h<<fps<<"ms"<<media-switchAt;
                            switchAt=media;
                            ++formatStep;
                        } else if (media-switchAt>9000) ok=false;
                    }
                    if (!ok) {
                        qCritical()<<"Loopback format failed"<<formatStep<<status.value("message")
                                   <<session->frames()->referenceSize();
                        stopping=true; session->stop(); return;
                    }
                }
                if (media%5000==0) qInfo()<<"Loopback media"<<media<<session->frames()->referenceSize()
                    <<"fps"<<(session->frames()->receivedFrames()-baseline)*1000.0/qMax<qint64>(1,clock.elapsed())<<"kbps"<<rate
                    <<"adaptive"<<transport.value("adaptive").toBool()<<"displays"<<services->displays().size()
                    <<"ratio"<<currentRatio<<"loss"<<transport.value("loss").toInt()
                    <<"recovered"<<transport.value("recovered").toULongLong()<<"failed"<<transport.value("lost").toULongLong();
                if (media>=qBound(30000,qEnvironmentVariableIntValue("JRC_WORKBENCH_SOAK_MS"),600000)) {
                    timer->stop();
                    const bool dual = qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_DUAL");
                    const QSize expected = dual ? StreamPolicy::raster(QJsonArray::fromVariantList(services->displays()),QSize(2560,1440))
                                                : QSize(qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_WIDE") ? 5120 : 2560,1440);
                    const bool groups = !dual || verifyLiveDisplayGroups(item,services->displays());
                    timer->start();
                    const bool live = qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_LIVE_FORMAT");
                    const bool liveOK = formatStep==formatSteps && session->liveBitrateLimit()==40000 &&
                                        rate>=15000 && session->frames()->receivedFps()>=50;
                    if (live) qInfo()<<"Loopback live budget"<<session->liveBitrateLimit()<<"kbps";
                    const bool packetLoss=qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_PACKET_LOSS");
                    const bool clean=qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_CLEAN");
                    const double steady=lateClock.isValid() ? (session->frames()->receivedFrames()-lateFrames)*1000.0/
                        qMax<qint64>(1,lateClock.elapsed()) : 0.0;
                    const bool actualOK=initial>0 && steady>=55 && currentRatio>=900 &&
                        rate>=earlyRate*0.90 && (!packetLoss || (minimum<earlyRate && minRatio<=800 && maxLoss>=4));
                    if(packetLoss||clean)
                        qInfo()<<"Loopback measured feedback: peak loss"<<maxLoss<<"% lowest ratio"<<minRatio
                               <<"final ratio"<<currentRatio<<"steady fps"<<steady<<"connections"<<connections->size();
                    passed = groups && (!live || liveOK) && connections->size()<=1
                        && session->frames()->referenceSize()==expected && session->frames()->receivedFrames()>baseline &&
                        !services->displays().isEmpty() && transport.value("adaptive").toBool() &&
                        ((packetLoss||clean) ? actualOK : (live ? minRatio<=650 : initial>minimum) && rate>minimum);
                    qInfo()<<"Loopback final sample"<<session->frames()->referenceSize()
                           <<"fps"<<session->frames()->receivedFps();
                    qInfo()<<"Loopback encoder targets"<<initial<<minimum<<rate<<"PASS"<<passed;
                    stopping=true; session->stop();
                }
            } else if (elapsed%5000==0) qInfo()<<"Loopback waiting"<<item->property("notice");
            if (!stopping && elapsed-media>50000) {
                qCritical("Loopback stream unavailable"); stopping=true; session->stop();
            }
        });
        timer->start();return;
    }
    if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_WINDOWS")) {
        QTimer::singleShot(600, window, [window,item,directory] {
            const bool passed = checkWorkbenchWindows(window,item,directory.absolutePath());
            if (!passed) qCritical("Independent window verification failed");
            QCoreApplication::exit(passed ? 0 : 1);
        });
        return;
    }
    if(qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_REAL_HELPER")) {
        QTimer::singleShot(600,window,[window,item,directory] {
            const auto waitFor=[](auto condition){QElapsedTimer timer;timer.start();while(!condition()&&timer.elapsed()<20000)QTest::qWait(50);return condition();};
            auto* access=item->findChild<LocalAccess*>(QStringLiteral("workbenchAccount"));
            auto* name=item->findChild<QObject*>(QStringLiteral("workbenchUsername"));
            auto* password=item->findChild<QObject*>(QStringLiteral("workbenchPassword"));
            auto* submit=item->findChild<QObject*>(QStringLiteral("workbenchLoginSubmit"));
            bool passed=access&&name&&password&&submit&&waitFor([&]{return !access->busy()&&access->verificationProcessId()>0;});
            passed = passed && access->verificationStarts == 2 && !access->state().contains("helperUnavailable");
            if (passed) qInfo("PASS helper FailedToStart retried exactly once and recovered");
            if(passed){
                QElapsedTimer login; login.start();
                name->setProperty("text",QStringLiteral("fixture-peer-account"));
                password->setProperty("text",QStringLiteral("synthetic-long-password"));
                passed=QMetaObject::invokeMethod(submit,"clicked")&&waitFor([&]{return !access->busy()&&access->state().value("loggedIn").toBool();});
                qInfo()<<"Viewer QA: helper restored account in ms"<<login.elapsed()<<passed<<"starting"<<access->state().value("starting");
            }
            if(passed){
                auto* sheet=item->findChild<QObject*>(QStringLiteral("workbenchLocalAccess"));
                passed=sheet&&QMetaObject::invokeMethod(sheet,"open");
                QTest::qWait(350);
                const auto size=QSizeF(sheet->property("width").toDouble(),sheet->property("height").toDouble());
                QSignalSpy busyChanges(access,&LocalAccess::busyChanged);
                QSignalSpy stateChanges(access,&LocalAccess::stateChanged);
                QSignalSpy visibility(sheet,SIGNAL(visibleChanged()));
                QSignalSpy heightChanges(sheet,SIGNAL(heightChanged()));
                // The cache snapshot precedes the first network check. Labels change
                // when it finishes, but the open panel must not move or disappear.
                passed=passed&&waitFor([&]{return !access->state().value("starting").toBool();});
                QTest::qWait(220);
                passed=passed&&visibility.isEmpty()&&heightChanges.isEmpty();
                qInfo()<<"Viewer QA: account panel stable when readiness arrived"<<passed;
                const auto origin=QPointF(sheet->property("x").toDouble(),sheet->property("y").toDouble());
                const auto dpr=window->devicePixelRatio();
                const auto rectangle=QRectF(origin*dpr,size*dpr).toAlignedRect().adjusted(12,12,-12,-12);
                const auto baseline=window->grabWindow().copy(rectangle).convertToFormat(QImage::Format_RGB32);
                // Real Java pipe: polling must not disable controls, resize or flash the open popup.
                for(int i=0;passed&&i<60;i++){
                    QTest::qWait(100);
                    passed=sheet->property("visible").toBool()&&!access->busy()
                            &&size==QSizeF(sheet->property("width").toDouble(),sheet->property("height").toDouble());
                    const auto frame=window->grabWindow().copy(rectangle).convertToFormat(QImage::Format_RGB32);
                    int changedPixels=0;
                    for(int y=0;y<frame.height();y++)for(int x=0;x<frame.width();x++)
                        if(frame.pixel(x,y)!=baseline.pixel(x,y))++changedPixels;
                    passed=passed&&frame.size()==baseline.size()&&changedPixels<frame.width()*frame.height()/10;
                }
                qInfo()<<"Viewer QA: helper status changes"<<stateChanges.size()<<"busy"<<busyChanges.size()
                       <<"visibility"<<visibility.size()<<"height"<<heightChanges.size()<<"stable pixels"<<passed;
                passed=passed&&busyChanges.isEmpty()&&stateChanges.size()<4&&visibility.isEmpty()&&heightChanges.isEmpty();
                if(passed){
                    passed=access->request({{"command",QStringLiteral("status")}})&&!access->busy()
                            &&access->request({{"command",QStringLiteral("privacy-off")}})&&access->busy()
                            &&waitFor([&]{return !access->busy();});
                }
                if(passed)window->grabWindow().save(directory.filePath(QStringLiteral("account-polling.png")));
                QMetaObject::invokeMethod(sheet,"close");
                qInfo(passed?"PASS real status polling keeps account popup geometry and controls stable; interactive click queued during polling":"Account polling verification failed");
            }
            if(passed){
                const auto previous=access->verificationProcessId();access->verificationCrashHelper();
                passed=waitFor([&]{return access->verificationProcessId()>0&&access->verificationProcessId()!=previous&&!access->busy();})
                    &&access->state().value("loggedIn").toBool()&&!access->state().value("online").toBool()
                    &&access->state().value("username").toString()==QStringLiteral("fixture-peer-account")
                    &&password->property("text").toString().isEmpty();
            }
            qInfo(passed?"PASS real packaged helper login, forced-helper-exit recovery and DPAPI automatic login; engine deliberately absent, no backend started":"Real packaged helper verification failed");
            QCoreApplication::exit(passed?0:1);
        });
        return;
    }
    if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_TRAY") ||
        qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_NATIVE_TRAY")) {
        QTimer::singleShot(900, window, [window, item] {
            const bool passed = checkWorkbenchTray(window, item, qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_NATIVE_TRAY"));
            if (passed) qInfo("Viewer QA: tray startup, background, restore and explicit exit passed");
            else qCritical("Tray verification failed");
            QCoreApplication::exit(passed ? 0 : 1);
        });
        return;
    }
    if (qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_CLOSE")) {
        QTimer::singleShot(600, window, [window, item, directory] {
            const bool passed = checkCloseConfirmation(window, item, directory);
            if (!passed) qCritical("Close confirmation verification failed");
            QCoreApplication::exit(passed ? 0 : 1);
        });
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
            if(qEnvironmentVariableIsSet("JRC_WORKBENCH_VERIFY_V3")){
                auto* access=window->findChild<LocalAccess*>();
                auto* update=window->findChild<QQuickItem*>("workbenchUpdate");
                auto* sheet=window->findChild<QObject*>("workbenchUpdateSheet");
                auto* confirm=window->findChild<QQuickItem*>("workbenchConfirmUpdate");
                if(!access||!update||!sheet||!confirm||!QMetaObject::invokeMethod(update,"clicked")||
                   !sheet->property("visible").toBool()||!confirm->isVisible()||access->verificationUpdates!=0){
                    qCritical("Could not open the update confirmation");QCoreApplication::exit(1);return;
                }
                QTest::qWait(180);
                window->grabWindow().save(directory.filePath("confirm-update.png"));
                QTest::keyClick(window,Qt::Key_Escape);
                QTest::qWait(100);
                if(sheet->property("visible").toBool()||access->verificationUpdates||
                   !QMetaObject::invokeMethod(update,"clicked")||!QMetaObject::invokeMethod(confirm,"clicked")
                   ||access->verificationUpdates!=1){qCritical("Update consent failed");QCoreApplication::exit(1);return;}
                qInfo("PASS update requires explicit confirmation and cancel starts no download");
                access->verificationUpdateState(true,false);
                QTest::qWait(100);
                if(access->verificationRestarts!=1){qCritical("Idle update did not restart");QCoreApplication::exit(1);return;}
                access->verificationUpdateState(false,false);
                QTest::qWait(50);
                if(!confirm->isVisible() || !QMetaObject::invokeMethod(confirm,"clicked") || access->verificationUpdates!=2) {
                    qCritical("Late publication was not offered");QCoreApplication::exit(1);return;
                }
                access->verificationUpdateState(true,true);
                QTest::qWait(100);
                auto* restart=window->findChild<QQuickItem*>("workbenchRestartUpdate");
                if(!restart||!restart->isVisible()||restart->isEnabled()||access->verificationRestarts!=1) {
                    qCritical("Active stream was interrupted");QCoreApplication::exit(1);return;
                }
                access->verificationUpdateState(true,false);
                QTest::qWait(100);
                if(!restart->isEnabled()||access->verificationRestarts!=1||!QMetaObject::invokeMethod(restart,"clicked")
                   ||access->verificationRestarts!=2){qCritical("Restart after stream failed");QCoreApplication::exit(1);return;}
                qInfo("PASS late local release, idle auto restart and deferred restart during an active stream");
            }
            // The workbench intercepts ordinary close requests to minimize to tray.
            QCoreApplication::exit(0);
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
