#pragma once
#include "backend/identitymanager.h"
#include "backend/nvcomputer.h"
#include <QNetworkAccessManager>
#include <QNetworkProxy>
#include <QNetworkReply>
#include <QNetworkRequest>
#include <QEventLoop>
#include <QTimer>
#include <QUrlQuery>
#include <QJsonObject>
#include <QJsonDocument>
#include <memory>
#include <stdexcept>

// These private routes support persistent TLS, unlike legacy GFE. Pin on EVERY response, including CA-valid certificates.
class PairedDesktopClient {
public:
    explicit PairedDesktopClient(const NvComputer& host):certificate(host.serverCert){
        base.setScheme(QStringLiteral("https"));base.setHost(host.activeAddress.address());base.setPort(host.activeHttpsPort);
        network.setProxy(QNetworkProxy(QNetworkProxy::NoProxy));
    }
    QJsonObject request(const QString& path,const QUrlQuery& query={}){
        auto url=base;url.setPath(path);url.setQuery(query);
        QNetworkRequest request(url);request.setSslConfiguration(IdentityManager::get()->getSslConfig());
        request.setAttribute(QNetworkRequest::Http2AllowedAttribute,false);
        request.setAttribute(QNetworkRequest::RedirectPolicyAttribute,QNetworkRequest::ManualRedirectPolicy);
        request.setAttribute(QNetworkRequest::ConnectionCacheExpiryTimeoutSecondsAttribute,30);
        std::unique_ptr<QNetworkReply> reply(network.get(request));
        QObject::connect(reply.get(),&QNetworkReply::sslErrors,reply.get(),[this,p=reply.get()](const QList<QSslError>& errors){
            if(!certificate.isNull()&&p->sslConfiguration().peerCertificate()==certificate)p->ignoreSslErrors(errors);
        });
        QByteArray bytes;bool oversized=false;
        const auto read=[&]{
            bytes+=reply->read(262145-bytes.size());
            if(bytes.size()>262144){oversized=true;reply->abort();}
        };
        QObject::connect(reply.get(),&QNetworkReply::readyRead,reply.get(),read);
        QEventLoop loop;QTimer timeout;timeout.setSingleShot(true);
        QObject::connect(&timeout,&QTimer::timeout,&loop,&QEventLoop::quit);
        QObject::connect(reply.get(),&QNetworkReply::finished,&loop,&QEventLoop::quit);
        timeout.start(2000);if(!reply->isFinished())loop.exec(QEventLoop::ExcludeUserInputEvents);
        if(!reply->isFinished())reply->abort();read();
        if(oversized||reply->error()!=QNetworkReply::NoError||reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt()!=200||
                certificate.isNull()||reply->sslConfiguration().peerCertificate()!=certificate)throw std::runtime_error("paired desktop route unavailable");
        QJsonParseError error;const auto data=QJsonDocument::fromJson(bytes,&error);
        if(error.error!=QJsonParseError::NoError||!data.isObject())throw std::runtime_error("invalid desktop metadata");
        return data.object();
    }
private:
    QNetworkAccessManager network;
    QSslCertificate certificate;
    QUrl base;
};
