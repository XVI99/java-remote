#pragma once
#include "backend/identitymanager.h"
#include "backend/nvcomputer.h"
#include <QNetworkAccessManager>
#include <QNetworkProxy>
#include <QNetworkReply>
#include <QNetworkRequest>
#include <QEventLoop>
#include <QTimer>
#include <QThread>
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
        return exchange(path,query,{});
    }
    QJsonObject post(const QString& path,const QJsonObject& object){
        return exchange(path,{},QJsonDocument(object).toJson(QJsonDocument::Compact));
    }
private:
    QJsonObject exchange(const QString& path,const QUrlQuery& query,const QByteArray& body){
        auto url=base;url.setPath(path);url.setQuery(query);
        QNetworkRequest request(url);request.setSslConfiguration(IdentityManager::get()->getSslConfig());
        request.setAttribute(QNetworkRequest::Http2AllowedAttribute,false);
        request.setAttribute(QNetworkRequest::RedirectPolicyAttribute,QNetworkRequest::ManualRedirectPolicy);
        request.setAttribute(QNetworkRequest::ConnectionCacheExpiryTimeoutSecondsAttribute,30);
        if (certificate.isNull()) throw std::runtime_error("missing paired certificate");
        if (!body.isEmpty()) request.setHeader(QNetworkRequest::ContentTypeHeader,QStringLiteral("application/json"));
        std::unique_ptr<QNetworkReply> reply(body.isEmpty()?network.get(request):network.post(request,body));
        // Check even a CA-valid replacement before transmitting a request body.
        // Reused TLS connections in this per-peer manager were checked on open.
        QObject::connect(reply.get(),&QNetworkReply::encrypted,reply.get(),[this,p=reply.get()]{
            if (p->sslConfiguration().peerCertificate()!=certificate) p->abort();
        });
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
        // The hex-encoded clipboard chunk can be 192 KiB. A slow data
        // request must not stall shutdown or extend metadata/format timeouts.
        const bool bulk = path == QStringLiteral("/jrc/clipboard/v2");
        QTimer cancelled;
        if (bulk) {
            QObject::connect(&cancelled,&QTimer::timeout,&loop,[&loop]{
                if (QThread::currentThread()->isInterruptionRequested()) loop.quit();
            });
            cancelled.start(75);
        }
        timeout.start(bulk ? 8000 : 2000);
        if (!reply->isFinished()) loop.exec(QEventLoop::ExcludeUserInputEvents);
        if(!reply->isFinished())reply->abort();read();
        if(oversized||reply->error()!=QNetworkReply::NoError||reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt()!=200||
                certificate.isNull()||reply->sslConfiguration().peerCertificate()!=certificate)throw std::runtime_error("paired desktop route unavailable");
        QJsonParseError error;const auto data=QJsonDocument::fromJson(bytes,&error);
        if(error.error!=QJsonParseError::NoError||!data.isObject())throw std::runtime_error("invalid desktop metadata");
        return data.object();
    }
    QNetworkAccessManager network;
    QSslCertificate certificate;
    QUrl base;
};
