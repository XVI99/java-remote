#pragma once

#include "backend/identitymanager.h"
#include <QByteArray>
#include <QVariantMap>
#include <openssl/pem.h>
#include <memory>

// Sign only this fixed-purpose challenge. Neither QML nor the account helper
// receives a private key, even when an operation is retried after a link change.
class FileControlProof {
public:
    // QML only needs to know when a peer becomes ready or changes its
    // challenge. Keep the actual challenge, key and signature in C++.
    const QVariantMap& versions() const { return epochs; }

    void update(const QVariantMap& challenges) {
        if (challenges == current) return;
        QVariantMap next;
        for (auto it = challenges.cbegin(); it != challenges.cend(); ++it) {
            const auto nonce = it.value().toByteArray();
            if (nonce.size() != 64 || QByteArray::fromHex(nonce).toHex() != nonce) continue;
            if (current.value(it.key()) == it.value() && epochs.contains(it.key())) {
                next.insert(it.key(),epochs.value(it.key()));
            } else {
                if (++generation == 0) ++generation;
                next.insert(it.key(),generation);
            }
        }
        epochs = next;
        current = challenges;
        if (!current.contains(target) || current.value(target).toByteArray() != challenge) {
            target.clear();
            challenge.clear();
            cached.clear();
        }
    }

    void attach(QVariantMap& command) {
        const auto action = command.value("action").toString();
        if (action != "copy" && action != "pull" && !(action == "browse" && command.value("side") == "remote") &&
                !(action == "send" && !command.value("destination").toString().isEmpty())) return;
        const auto peer = command.value("target").toString();
        const auto nonce = current.value(peer).toByteArray();
        if (nonce.size() != 64 || QByteArray::fromHex(nonce).toHex() != nonce) return;
        if (peer != target || nonce != challenge || cached.isEmpty()) {
            cached = sign(nonce);
            target = peer;
            challenge = nonce;
        }
        command.insert(cached);
    }

    // Also used by the isolated native verification fixture.
    static QVariantMap sign(const QByteArray& nonce) {
        if (nonce.size() != 64 || QByteArray::fromHex(nonce).toHex() != nonce) return {};
        const auto keyData = IdentityManager::get()->getPrivateKey();
        std::unique_ptr<BIO,decltype(&BIO_free)> input(BIO_new_mem_buf(keyData.constData(),int(keyData.size())), BIO_free);
        if (!input) return {};
        std::unique_ptr<EVP_PKEY,decltype(&EVP_PKEY_free)> key(
            PEM_read_bio_PrivateKey(input.get(),nullptr,nullptr,nullptr), EVP_PKEY_free);
        std::unique_ptr<EVP_MD_CTX,decltype(&EVP_MD_CTX_free)> ctx(EVP_MD_CTX_new(), EVP_MD_CTX_free);
        const auto message = QByteArrayLiteral("giantsRemote-file-access-v1\n") + nonce;
        if (!key || !ctx || EVP_DigestSignInit(ctx.get(),nullptr,EVP_sha256(),nullptr,key.get()) != 1 ||
                EVP_DigestSignUpdate(ctx.get(),message.constData(),size_t(message.size())) != 1) return {};
        size_t length = 0;
        if (EVP_DigestSignFinal(ctx.get(),nullptr,&length) != 1 || !length || length > 1536) return {};
        QByteArray signedData(qsizetype(length),Qt::Uninitialized);
        if (EVP_DigestSignFinal(ctx.get(),reinterpret_cast<unsigned char*>(signedData.data()),&length) != 1) return {};
        signedData.resize(qsizetype(length));
        return {{"controlPem",QString::fromLatin1(IdentityManager::get()->getCertificate().toBase64())},
                {"controlProof",QString::fromLatin1(signedData.toBase64())}};
    }

private:
    QVariantMap current, cached, epochs;
    quint32 generation = 0;
    QString target;
    QByteArray challenge;
};
