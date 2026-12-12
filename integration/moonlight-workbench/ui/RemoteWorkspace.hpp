#pragma once

#include <QObject>
#include <QPointer>
#include <QVariantList>
#include <QVariantMap>
#include <QWindow>
#include <QUuid>
#include <QRectF>
#include "StreamPolicy.hpp"
#include <QGuiApplication>
#include <QScreen>
#include <QAbstractListModel>
#include <climits>

class DisplayGroup:public QObject{
    Q_OBJECT
    Q_PROPERTY(QString id READ id CONSTANT)
    Q_PROPERTY(QStringList screens READ screens NOTIFY screensChanged)
    Q_PROPERTY(QString selected READ selected WRITE setSelected NOTIFY selectedChanged)
    Q_PROPERTY(bool controlMode READ controlMode WRITE setControlMode NOTIFY controlModeChanged)
    Q_PROPERTY(int initialX MEMBER initialX CONSTANT)
    Q_PROPERTY(int initialY MEMBER initialY CONSTANT)
public:
    explicit DisplayGroup(QStringList screens,QObject* parent):QObject(parent),values(std::move(screens)){
        if(!values.isEmpty())selection=values.first();
    }
    QString id()const{return identity;}
    QStringList screens()const{return values;}
    QString selected()const{return selection;}
    bool controlMode()const{return control;}
    void setSelected(const QString& value){if(values.contains(value)&&selection!=value){selection=value;emit selectedChanged();}}
    void setControlMode(bool value){if(control!=value){control=value;emit controlModeChanged();}}
    void replace(QStringList next){
        if(values==next)return;values=std::move(next);
        if(!values.contains(selection)){selection=values.isEmpty()?QString():values.first();emit selectedChanged();}
        emit screensChanged();
    }
    Q_INVOKABLE void registerWindow(QWindow* value){
        window=value;
        if(window&&initialX!=INT_MIN){
            auto* screen=QGuiApplication::screenAt(QPoint(initialX,initialY));
            if(!screen)screen=QGuiApplication::primaryScreen();
            if(screen){window->setScreen(screen);const auto area=screen->availableGeometry();
                window->setPosition(qBound(area.left(),initialX,qMax(area.left(),area.right()-window->width())),
                                    qBound(area.top(),initialY,qMax(area.top(),area.bottom()-window->height())));}
        }
    }
    int initialX=INT_MIN,initialY=INT_MIN;
    QPointer<QWindow> window;
signals:
    void screensChanged();
    void selectedChanged();
    void controlModeChanged();
private:
    QString identity=QUuid::createUuid().toString(QUuid::WithoutBraces);
    QStringList values;
    QString selection;
    bool control=true;
};

class RemoteWorkspace:public QAbstractListModel{
    Q_OBJECT
    Q_PROPERTY(QVariantList groups READ groups NOTIFY groupsChanged)
    Q_PROPERTY(bool active READ active NOTIFY activeChanged)
    Q_PROPERTY(QSizeF canvasSize READ canvasSize NOTIFY displaysChanged)
    Q_PROPERTY(QString desiredScreen READ desiredScreen NOTIFY routeChanged)
public:
    explicit RemoteWorkspace(QObject* parent=nullptr):QAbstractListModel(parent){
        connect(this,&RemoteWorkspace::groupsChanged,this,&RemoteWorkspace::routeChanged);
        connect(this,&RemoteWorkspace::displaysChanged,this,&RemoteWorkspace::routeChanged);
        connect(this,&RemoteWorkspace::activeChanged,this,&RemoteWorkspace::routeChanged);
    }
    int rowCount(const QModelIndex& parent={})const override{return parent.isValid()?0:windows.size();}
    QVariant data(const QModelIndex& index,int role)const override{return index.isValid()&&index.row()<windows.size()&&role==Qt::UserRole?QVariant::fromValue(windows.at(index.row())):QVariant{};}
    QHash<int,QByteArray> roleNames()const override{return {{Qt::UserRole,"displayGroup"}};}
    QVariantList groups()const{QVariantList result;for(auto* group:windows)result.append(QVariant::fromValue(group));return result;}
    bool active()const{return opened;}
    QSizeF canvasSize()const{return bounds.size();}
    Q_INVOKABLE QString screenKey(const QString& id)const{
        const int i=displayIds.indexOf(id);
        return i>=0 && i<keys.size() ? keys.at(i) : QString();
    }
    Q_INVOKABLE QSizeF screenSize(const QString& id)const{
        const int i=displayIds.indexOf(id);
        if(i<0 || i>=displays.size()) return {};
        const auto display=displays.at(i).toMap();
        return QSizeF(display.value("width").toInt(),display.value("height").toInt());
    }
    QString desiredScreen()const{
        if(!opened || windows.isEmpty() || displays.isEmpty()) return {};
        if(windows.size()>1 || keys.isEmpty()) return QStringLiteral("all");
        return screenKey(windows.first()->selected());
    }
    Q_INVOKABLE void begin(bool control){
        if(!windows.isEmpty())return;
        displays.clear();displayIds.clear();keys.clear();bounds={};emit displaysChanged();
        auto* group=new DisplayGroup({QStringLiteral("desktop")},this);group->setControlMode(control);
        connect(group,&DisplayGroup::selectedChanged,this,&RemoteWorkspace::routeChanged);
        beginInsertRows({},0,0);windows.append(group);endInsertRows();
        opened=true;emit groupsChanged();emit activeChanged();
    }
    Q_INVOKABLE void clear(){
        const auto retired=windows;beginResetModel();windows.clear();endResetModel();opened=false;emit groupsChanged();emit activeChanged();
        for(auto* group:retired)group->deleteLater();
    }
    Q_INVOKABLE void setDisplays(const QVariantList& incoming){
        if(incoming.isEmpty()||incoming==displays)return;
        const auto layout=StreamPolicy::displayLayout(QJsonArray::fromVariantList(incoming));
        if(!layout.valid())return;
        const auto& ids=layout.ids;
        displays=incoming;
        displayIds=ids;
        keys=StreamPolicy::screenKeys(QJsonArray::fromVariantList(incoming));
        bounds=layout.bounds;
        if(!windows.isEmpty()){
            QStringList represented;
            for(auto* group:windows){
                QStringList live;
                for(const auto& id:group->screens())if(ids.contains(id)){live.append(id);represented.append(id);}
                group->replace(live);
            }
            auto* receiver=windows.first();auto live=receiver->screens();
            for(const auto& id:ids)if(!represented.contains(id))live.append(id);
            receiver->replace(live);
            const auto old=windows;
            for(auto* group:old)if(group->screens().isEmpty()){
                int row=windows.indexOf(group);beginRemoveRows({},row,row);windows.removeAt(row);endRemoveRows();group->deleteLater();
            }
            emit groupsChanged();
        }
        emit displaysChanged();
    }
    Q_INVOKABLE QString screenLabel(const QString& id)const{
        int index=0;
        for(const auto& value:displays){++index;const auto display=value.toMap();if(display.value(QStringLiteral("id")).toString()==id)
            return QStringLiteral("显示屏 %1（%2）").arg(index).arg(display.value(QStringLiteral("name")).toString());}
        return QStringLiteral("远程桌面");
    }
    Q_INVOKABLE QRectF screenRect(const QString& id)const{
        if(bounds.isEmpty())return QRectF(0,0,1,1);
        for(const auto& value:displays){const auto display=value.toMap();if(display.value(QStringLiteral("id")).toString()==id)
            return QRectF((display.value(QStringLiteral("x")).toDouble()-bounds.x())/bounds.width(),
                          (display.value(QStringLiteral("y")).toDouble()-bounds.y())/bounds.height(),
                          display.value(QStringLiteral("width")).toDouble()/bounds.width(),
                          display.value(QStringLiteral("height")).toDouble()/bounds.height());}
        return QRectF(0,0,1,1);
    }
    Q_INVOKABLE void detach(QString groupId,QString screen,double x,double y){
        auto* source=find(groupId);if(!source||!source->screens().contains(screen))return;
        if(source->screens().size()==1){if(source->window)source->window->setPosition(int(x)-40,int(y)-20);return;}
        auto remaining=source->screens();remaining.removeAll(screen);source->replace(remaining);
        auto* detached=new DisplayGroup({screen},this);detached->setControlMode(source->controlMode());
        connect(detached,&DisplayGroup::selectedChanged,this,&RemoteWorkspace::routeChanged);
        detached->initialX=int(x)-40;detached->initialY=int(y)-20;
        const int row=windows.size();beginInsertRows({},row,row);windows.append(detached);endInsertRows();emit groupsChanged();
    }
    Q_INVOKABLE void closeGroup(const QString& id){
        auto* source=find(id);if(!source)return;
        if(windows.size()==1){opened=false;emit activeChanged();emit lastWindowClosed();return;}
        DisplayGroup* receiver=nullptr;
        for(auto* group:windows)if(group!=source&&(!receiver||(group->window&&group->window->isActive())))receiver=group;
        auto next=receiver->screens();for(const auto& screen:source->screens())if(!next.contains(screen))next.append(screen);
        QStringList ordered;
        for(const auto& value:displays){const auto screen=value.toMap().value(QStringLiteral("id")).toString();if(next.contains(screen))ordered.append(screen);}
        for(const auto& screen:next)if(!ordered.contains(screen))ordered.append(screen);
        receiver->replace(ordered);const int row=windows.indexOf(source);beginRemoveRows({},row,row);windows.removeAt(row);endRemoveRows();emit groupsChanged();source->deleteLater();
        present(receiver->window);
    }
    Q_INVOKABLE void showActive(){
        if(windows.isEmpty())return;
        auto* group=windows.first();for(auto* value:windows)if(value->window&&value->window->isActive())group=value;
        present(group->window);
    }
    Q_INVOKABLE void minimizeAll(){
        for(auto* group:windows)if(group->window)
            group->window->setWindowStates(group->window->windowStates() | Qt::WindowMinimized);
    }
    Q_INVOKABLE bool allMinimized()const{
        if(windows.isEmpty())return false;
        for(auto* group:windows)if(!group->window||group->window->visibility()!=QWindow::Minimized)return false;
        return true;
    }
signals:
    void groupsChanged();
    void displaysChanged();
    void routeChanged();
    void activeChanged();
    void lastWindowClosed();
private:
    static void present(QWindow* window){
        if(!window)return;
        // Bringing a viewer forward should preserve its fullscreen or maximized state.
        window->setWindowStates(window->windowStates() & ~Qt::WindowMinimized);
        window->raise();
        window->requestActivate();
    }
    DisplayGroup* find(const QString& id)const{for(auto* group:windows)if(group->id()==id)return group;return nullptr;}
    QList<DisplayGroup*> windows;
    QVariantList displays;
    QStringList displayIds,keys;
    QRectF bounds;
    bool opened=false;
};
