#pragma once

#include "PeerServices.hpp"
#include <QFile>

// Same production client and transaction code as a viewer, but both clipboards
// are disposable byte arrays. Never opens the interactive system clipboard.
static bool verifyClipboardBundle(const QString& certificate, int port, bool paired) {
    using namespace ClipboardExchange;
    QFile input(certificate);
    if (!input.open(QIODevice::ReadOnly)) return false;
    NvComputer host;
    host.isNvidiaServerSoftware=false;
    host.activeAddress=NvAddress(QStringLiteral("127.0.0.1"),uint16_t(port+5));
    host.activeHttpsPort=uint16_t(port);
    host.serverCert=QSslCertificate(input.readAll());
    if (host.serverCert.isNull()) return false;
    PairedDesktopClient client(host);
    bytes sample;
    const std::u16string line=u"中文\U0001f680\r\nplain text\t";
    std::u16string text;
    text.reserve(400000*line.size());
    for (int i=0;i<400000;i++) text+=line;
    append(sample,kind::text,reinterpret_cast<const unsigned char*>(text.c_str()),(text.size()+1)*2);
    const char html[]="Version:1.0\r\nStartHTML:-1\r\nEndHTML:-1\r\n<b>Hi</b>";
    const char rtf[]="{\\rtf1\\ansi {\\b Hi}}";
    append(sample,kind::html,reinterpret_cast<const unsigned char*>(html),sizeof(html));
    append(sample,kind::rtf,reinterpret_cast<const unsigned char*>(rtf),sizeof(rtf));
    const auto png=QByteArray::fromHex("89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c489"
                                       "0000000d49444154789c63606466f90f0001190108783428650000000049454e44ae426082");
    append(sample,kind::png,reinterpret_cast<const unsigned char*>(png.constData()),png.size());
    bool written=false;
    auto read = [&](DWORD,bytes& data) { data=sample; return status::ok; };
    auto write = [&](const bytes& data,DWORD local,DWORD& after,auto valid){
        int count=0;
        if (!valid() || local!=14 || data!=sample ||
                !unpack(data,[&](auto,auto,auto){++count;return true;}) || count!=4) return status::invalid;
        written=true;
        after=15;
        return status::ok;
    };
    auto post = [&](const QJsonObject& request) { return client.post("/jrc/clipboard/v2",request); };
    try {
        auto send=exchange("12345","41",13,true,post,[]{return DWORD(13);},read,write);
        if (!paired || send.state!=status::ok || send.remote!="42" || written) return false;
        auto pull=exchange("12345","42",14,false,post,[]{return DWORD(14);},read,write);
        if (pull.state!=status::ok || !written || pull.local!=15) return false;
        written=false;
        auto stale=exchange("12345","43",14,false,post,[]{return DWORD(14);},read,write);
        return !written && stale.state!=status::ok;
    } catch (const std::exception&) {
        return !paired && !written;
    }
}
