// Exercise the production Windows codec and transaction handler without
// registering formats, creating windows or opening the interactive clipboard.
#define NOMINMAX
#define JRC_DESKTOP_TEXT_ONLY
#include <windows.h>
#include <iostream>
#include <map>
#include <stdexcept>
#include <string>
#include <vector>
#include <nlohmann/json.hpp>
#include "jrc_session_access.hpp"

#define CHECK(condition) do { if (!(condition)) throw std::runtime_error( \
    "line " + std::to_string(__LINE__) + ": " #condition); } while (false)

// Keep the real movable allocations and Win32 bitmap structures. Only the
// isolated map can take ownership of a published HGLOBAL in this program.
namespace fixture {
    static DWORD revision = 42;
    static bool busy = false, opened = false;
    static int clears = 0;
    static std::map<UINT, HGLOBAL> formats;
    static UINT format(const wchar_t *name) {
        static std::map<std::wstring, UINT> ids;
        return ids.emplace(name, 0xc000u + static_cast<UINT>(ids.size())).first->second;
    }
    static BOOL open(HWND) {
        if (busy || opened) return FALSE;
        return opened = true;
    }
    static BOOL close() { opened = false; return TRUE; }
    static void reset() {
        for (const auto &entry : formats) GlobalFree(entry.second);
        formats.clear();
        ++revision;
    }
    static BOOL empty() {
        CHECK(opened);
        reset();
        ++clears;
        return TRUE;
    }
    static HGLOBAL set(UINT id, HGLOBAL value) {
        CHECK(opened && value && formats.emplace(id, value).second);
        ++revision;
        return value;
    }
    static void put(UINT id, const std::vector<unsigned char> &data) {
        HGLOBAL value = GlobalAlloc(GMEM_MOVEABLE | GMEM_ZEROINIT, data.size());
        CHECK(value && !formats.count(id));
        void *dest = GlobalLock(value);
        CHECK(dest);
        std::memcpy(dest, data.data(), data.size());
        GlobalUnlock(value);
        formats.emplace(id, value);
        ++revision;
    }
}

#define RegisterClipboardFormatW(name) fixture::format(name)
#define OpenClipboard(window) fixture::open(window)
#define CloseClipboard() fixture::close()
#define GetClipboardSequenceNumber() fixture::revision
#define IsClipboardFormatAvailable(id) (fixture::formats.count(id) != 0)
#define GetClipboardData(id) fixture::formats.at(id)
#define EmptyClipboard() fixture::empty()
#define SetClipboardData(id, value) fixture::set(id,value)
#define CreateWindowExW(...) reinterpret_cast<HWND>(std::uintptr_t{1})
#define DestroyWindow(window) ((void)0)
#include "jrc_clipboard_service.hpp"
#undef DestroyWindow
#undef CreateWindowExW
#undef SetClipboardData
#undef EmptyClipboard
#undef GetClipboardData
#undef IsClipboardFormatAvailable
#undef GetClipboardSequenceNumber
#undef CloseClipboard
#undef OpenClipboard
#undef RegisterClipboardFormatW

#ifdef JRC_CLIP_QT
#include <QCoreApplication>
#include <QJsonDocument>
#include "ClipboardExchange.hpp"
#include "WorkbenchInputState.hpp"
#endif

namespace {
    using namespace jrc::clip;
    using jrc::desktop_services::hex;
    constexpr std::uint32_t session = 9;
    constexpr const char *transaction_id = "0123456789abcdef0123456789abcdef";

    template<std::size_t N> bytes ascii(const char (&data)[N]) {
        return bytes(data, data + N); // includes the native terminator
    }

    bytes unicode(std::size_t count = 1) {
        constexpr char16_t line[] = u"\u4e2d\u6587\U0001f680\r\nplain text\t";
        std::u16string value;
        while (count--) value += line;
        const auto *p = reinterpret_cast<const unsigned char *>(value.c_str());
        return bytes(p,p + (value.size()+1) * sizeof(char16_t));
    }

    const bytes html = ascii("Version:1.0\r\nStartHTML:0000000105\r\nEndHTML:0000000178\r\n"
                             "StartFragment:0000000137\r\nEndFragment:0000000146\r\n"
                             "<html><body><!--StartFragment--><b>Hi</b><!--EndFragment--></body></html>");
    const bytes rtf = ascii("{\\rtf1\\ansi {\\b Hi} \\{X\\} {\\pict\\pngblip\\bin4 A\0{} }}");
    // One RGBA pixel, with an actual zlib stream and PNG chunk checksums.
    const bytes png {
        0x89,0x50,0x4e,0x47,0x0d,0x0a,0x1a,0x0a,0x00,0x00,0x00,0x0d,0x49,0x48,0x44,0x52,
        0x00,0x00,0x00,0x01,0x00,0x00,0x00,0x01,0x08,0x06,0x00,0x00,0x00,0x1f,0x15,0xc4,
        0x89,0x00,0x00,0x00,0x0d,0x49,0x44,0x41,0x54,0x78,0x9c,0x63,0x60,0x64,0x66,0xf9,
        0x0f,0x00,0x01,0x19,0x01,0x08,0x78,0x34,0x28,0x65,0x00,0x00,0x00,0x00,0x49,0x45,
        0x4e,0x44,0xae,0x42,0x60,0x82
    };

    bytes bitmap(bool v5) {
        BITMAPV5HEADER header {};
        header.bV5Size = v5 ? sizeof(header) : sizeof(BITMAPINFOHEADER);
        header.bV5Width = 3;
        header.bV5Height = v5 ? -2 : 2;
        header.bV5Planes = 1;
        header.bV5BitCount = v5 ? 32 : 24;
        header.bV5SizeImage = 24; // two DWORD-aligned scanlines
        header.bV5CSType = 0x73524742; // LCS_sRGB
        bytes result(header.bV5Size + header.bV5SizeImage, 0x5a);
        std::memcpy(result.data(), &header, header.bV5Size);
        return result;
    }

    bytes record(kind id, const bytes &value) {
        bytes result;
        append(result,id,value.data(),value.size());
        return result;
    }

    bool valid(const bytes &data) {
        return unpack(data, [](kind, const unsigned char *, std::size_t) {return true;});
    }

    void test_formats() {
        for (auto type : {kind::dib,kind::dib5}) {
            auto data = bitmap(type == kind::dib5);
            CHECK(valid(record(type,data)));
            auto cut = data;
            cut.pop_back();
            CHECK(!valid(record(type,cut)));
            data[12] = 2; // invalid plane count
            CHECK(!valid(record(type,data)));
        }
        auto linked = bitmap(true);
        linked[offsetof(BITMAPV5HEADER,bV5ProfileData)] = 1;
        CHECK(!valid(record(kind::dib5,linked)));
        auto huge = bitmap(false);
        std::memset(huge.data()+4,0x7f,4);
        CHECK(!valid(record(kind::dib,huge)));
        CHECK(!valid(record(kind::dib5,bitmap(false))));
        CHECK(valid(record(kind::png,png)));
        for (std::size_t offset : {0,9,43,69}) {
            auto corrupt = png;
            corrupt[offset] ^= 1;
            CHECK(!valid(record(kind::png,corrupt)));
        }
        CHECK(valid(record(kind::html,html)));
        CHECK(valid(record(kind::rtf,rtf)));
        CHECK(valid(record(kind::html,ascii("Version:1.0\r\nStartHTML:-1\r\nEndHTML:-1\r\n<b>Hi</b>"))));
        auto broken = html;
        broken[std::string("Version:1.0\r\nStartHTML:").size()] = '9';
        CHECK(!valid(record(kind::html,broken)));
        CHECK(!valid(record(kind::rtf,ascii("{\\rtf1\\bin88 x}"))));
        CHECK(!valid(record(kind::text,bytes{1,0,0})));
        CHECK(!valid(record(kind::text,bytes{0,0,1,0})));
        auto data = record(kind::text,unicode());
        auto duplicate = data;
        duplicate.insert(duplicate.end(),data.begin(),data.end());
        CHECK(!valid(duplicate));
        for (auto n = data.size(); n--;) CHECK(!valid(bytes(data.begin(), data.begin()+n)));
        data[0] = 77;
        CHECK(!valid(data));
        std::fill(data.begin()+1,data.begin()+9,0xff);
        data[0] = static_cast<unsigned char>(kind::text);
        CHECK(!valid(data));
        std::cout << "PASS wire framing, Unicode, CF_HTML, binary RTF, PNG, DIB, DIBV5 and corrupt input\n";
    }

    void test_local() {
        for (const auto id : {UINT(CF_HDROP),origin(),fixture::format(L"FileGroupDescriptorW"),
                               fixture::format(L"ExcludeClipboardContentFromMonitorProcessing")}) {
            fixture::reset();
            fixture::put(CF_UNICODETEXT,unicode());
            fixture::put(id,{1});
            bytes data;
            CHECK(read(fixture::revision,data) == status::omitted && data.empty());
            CHECK(jrc::desktop_services::clipboard(fixture::revision,0).at("hasText")==false);
        }
        for (auto name : {L"CanIncludeInClipboardHistory", L"CanUploadToCloudClipboard"}) {
            for (unsigned char allow : {0,1}) {
                fixture::reset();
                fixture::put(CF_UNICODETEXT,unicode());
                fixture::put(fixture::format(name),{allow,0,0,0});
                bytes data;
                const auto state = read(fixture::revision,data);
                CHECK(allow ? state==status::ok : state==status::omitted && data.empty());
                CHECK(jrc::desktop_services::clipboard(fixture::revision,0).at("hasText")==bool(allow));
            }
        }
        // Data may occupy less than a movable allocation. The provider can
        // omit the terminator, and padding must never travel over the wire.
        for (auto id : {kind::html,kind::rtf}) {
            fixture::reset();
            const auto &clean = id == kind::html ? html : rtf;
            auto padded = clean;
            padded.pop_back();
            padded.insert(padded.end(),64,0x39);
            fixture::put(native(id),padded);
            bytes data;
            CHECK(read(fixture::revision,data)==status::ok);
            CHECK(data==record(id,clean));
        }
        fixture::reset();
        fixture::put(CF_UNICODETEXT,unicode());
        bytes data;
        DWORD actual = 0;
        const auto original = fixture::revision;
        CHECK(read(original,data)==status::ok && data==record(kind::text,unicode()));
        CHECK(read(original-1,data)==status::changed);
        data = record(kind::text,unicode());
        auto granted = []{ return true; };
        fixture::busy = true;
        CHECK(publish(data,original,actual,granted)==status::busy);
        fixture::busy = false;
        CHECK(publish(data,original-1,actual,granted)==status::changed);
        CHECK(publish(data,original,actual,[]{return false;})==status::changed);
        data.push_back(0);
        CHECK(publish(data,original,actual,granted)==status::invalid);
        CHECK(fixture::revision==original && !fixture::opened && fixture::clears==0);
        std::cout << "PASS privacy flags, padding, file and echo suppression, busy, concurrent copy and revocation\n";
    }

    struct peer {
        jrc::session_access access;
        std::uint64_t scope;
        bool active = true;
        int reads = 0, writes = 0;
        std::string owner = "test";
        explicit peer() {
            access.set_control(true);
            scope = grant();
        }
        std::uint64_t grant() const { return access.scope(session,"test",owner,active); }
        json request(const std::string &op, std::uint64_t offset = 0) const {
            return {{"op",op},{"id",transaction_id},{"scope",std::to_string(scope)},
                    {"revision",std::to_string(fixture::revision)},{"offset",std::to_string(offset)}};
        }
        json push(const bytes &data, std::size_t offset = 0) const {
            auto msg = request("push",offset);
            const auto count = std::min(chunk_size,data.size()-offset);
            msg["total"] = std::to_string(data.size());
            msg["data"] = hex(data.data()+offset,count);
            return msg;
        }
        json send(const json &msg, bool revokeDuring = false) {
            const auto supplied = grant();
            auto granted = [&]{return supplied && supplied == grant();};
            return jrc::clip::exchange(msg,supplied,granted,[&](DWORD revision, bytes &data) {
                ++reads;
                auto state = read(revision,data);
                if (revokeDuring) access.set_control(false);
                return state;
            },[&](const bytes &data, DWORD revision, DWORD &actual, auto valid) {
                ++writes;
                if (revokeDuring) access.set_control(false);
                return publish(data,revision,actual,valid);
            },[]{return fixture::revision;});
        }
    };

    void test_round_trip() {
        fixture::reset();
        const auto text = unicode(400000);
        CHECK(text.size()==13600002);
        bytes combined;
        const auto add = [&](kind type,const bytes &value) {
            auto padded = value;
            padded.insert(padded.end(),8,0x7a);
            fixture::put(native(type),padded);
            append(combined,type,value.data(),value.size());
        };
        add(kind::html,html);
        add(kind::rtf,rtf);
        add(kind::text,text);
        add(kind::png,png);
        add(kind::dib5,bitmap(true));
        peer test;
        const auto source = fixture::revision;
        for (std::size_t at=0; at<combined.size(); at+=chunk_size) {
            const auto reply = test.send(test.request("pull",at));
            CHECK(reply.at("ok")==true && reply.at("revision")==std::to_string(source));
            CHECK(reply.at("offset")==std::to_string(at) && reply.at("total")==std::to_string(combined.size()));
            CHECK(reply.at("data")==hex(combined.data()+at,std::min(combined.size()-at,chunk_size)));
        }
        CHECK(test.reads==1 && test.writes==0);
        CHECK(test.send(test.request("pull",chunk_size)).at("reason")=="expired");
        fixture::reset();
        const auto dest = fixture::revision;
        for (std::size_t at=0; at<combined.size(); at+=chunk_size) {
            auto msg = test.push(combined,at);
            CHECK(msg.dump().size()<=2*chunk_size+512);
            const auto reply = test.send(msg);
            CHECK(reply.at("ok")==true && reply.at("offset")==std::to_string(std::min(at+chunk_size,combined.size())));
            CHECK(fixture::revision==dest);
        }
        const auto commit = test.request("commit",combined.size());
        const auto reply = test.send(commit);
        CHECK(reply.at("ok")==true && reply.at("revision")==std::to_string(fixture::revision));
        CHECK(test.writes==1 && fixture::formats.size()==6 && fixture::formats.count(origin()));
        CHECK(test.send(commit).at("ok")==false);
        CHECK(test.send(test.request("pull")).at("omitted")==true);
        GlobalFree(fixture::formats.at(origin()));
        fixture::formats.erase(origin());
        bytes recovered;
        CHECK(read(fixture::revision,recovered)==status::ok && combined==recovered);
        std::cout << "PASS bidirectional " << combined.size() << " bytes in "
                  << ((combined.size()+chunk_size-1)/chunk_size) << " chunks per direction and no echo\n";
    }

    void test_transactions() {
        peer test;
        const auto original = fixture::revision;
        const auto first = test.request("pull");
        test.owner = "another";
        CHECK(test.send(first).at("ok")==false);
        test.owner = "test";
        test.active = false;
        CHECK(test.send(first).at("ok")==false);
        test.active = true;
        test.access.set_control(false);
        CHECK(test.send(first).at("ok")==false);
        test.access.set_control(true);
        CHECK(test.send(first).at("ok")==false);
        test.scope = test.grant();
        for (auto key : {"id","op","scope","revision","offset"}) {
            auto incomplete = test.request("pull");
            incomplete.erase(key);
            CHECK(test.send(incomplete).at("ok")==false);
        }
        CHECK(!test.reads && !test.writes);
        const auto large = record(kind::text,unicode(6000));
        CHECK(large.size()>chunk_size*2 && large.size()<chunk_size*3);
        const auto start = test.push(large);
        const auto end = test.push(large,chunk_size*2);
        CHECK(test.send(end).at("ok")==false);
        CHECK(test.send(start).at("ok")==true);
        CHECK(test.send(end).at("ok")==false);
        CHECK(test.send(start).at("ok")==true);
        CHECK(test.send(test.request("commit",large.size())).at("ok")==false);
        CHECK(test.send(start).at("ok")==true);
        auto other = test.push(large,chunk_size);
        other["id"] = std::string(32,'f');
        CHECK(test.send(other).at("ok")==false);
        auto wrong = test.push(large,chunk_size);
        wrong["total"]=std::to_string(large.size()+1);
        CHECK(test.send(wrong).at("ok")==false);
        const auto singleCopy = record(kind::text,unicode());
        const auto commit = test.request("commit",singleCopy.size());
        auto malformed = test.push(singleCopy);
        malformed.at("data").get_ref<std::string &>()[2]='?';
        CHECK(test.send(malformed).at("ok")==false);
        CHECK(test.send(test.push(singleCopy)).at("ok")==true);
        auto job = clipboard_slot::open(test.scope,original,transaction_id,true,false);
        CHECK(job);
        job->deadline = transaction::clock::now()-std::chrono::seconds(1);
        CHECK(test.send(commit).at("reason")=="expired");
        clipboard_slot::expire();
        CHECK(test.send(test.push(singleCopy)).at("ok")==true);
        clipboard_slot::expire(session);
        CHECK(test.send(commit).at("reason")=="expired");
        CHECK(test.send(test.push(singleCopy)).at("ok")==true);
        CHECK(test.send(commit,true).at("ok")==false);
        CHECK(fixture::revision==original);
        test.access.set_control(true);
        test.scope = test.grant();
        CHECK(test.send(test.request("pull"),true).at("ok")==false);
        CHECK(fixture::revision==original);
        test.access.set_control(true);
        test.scope = test.grant();
        auto stale = test.request("commit",singleCopy.size());
        CHECK(test.send(test.push(singleCopy)).at("ok")==true);
        ++fixture::revision;
        CHECK(test.send(stale).at("reason")=="changed");
        CHECK(fixture::revision==original+1 && !fixture::opened);
        std::cout << "PASS owner, control, revocation, timeout, conflicts, ordering, incomplete and malformed transactions\n";
    }

#ifdef JRC_CLIP_QT
    // Serialize through Qt and parse on the native host. The reverse path
    // also crosses an actual UTF-8 JSON boundary, without network or TLS.
    struct link_test {
        peer server;
        DWORD local = 17;
        bytes source, received;
        int posts = 0;
        std::atomic_uint spacing{0};
        QElapsedTimer previous;
        int pacedChunks = 0;
        enum fault { none, local_copy, remote_copy, cancel, bad_offset, bad_hex, changed_total };

        ClipboardExchange::Result run(bool sending, fault inject=none) {
            posts = 0;
            const auto post = [&](const QJsonObject &body) {
                ++posts;
                if (spacing.load() && body.value("op").toString() != "commit") {
                    if (posts>1) {
                        CHECK(previous.elapsed() >= qint64(spacing.load()));
                        ++pacedChunks;
                    }
                    previous.start();
                }
                const auto json_body = QJsonDocument(body).toJson(QJsonDocument::Compact);
                CHECK(json_body.size() <= 2*qsizetype(chunk_size)+512);
                const auto response = server.send(json::parse(json_body.toStdString())).dump();
                CHECK(response.size() <= 262144);
                auto reply = QJsonDocument::fromJson(QByteArray::fromStdString(response)).object();
                if (posts==1) {
                    if (inject==local_copy) ++local;
                    if (inject==remote_copy) ++fixture::revision;
                    if (inject==cancel) QThread::currentThread()->requestInterruption();
                    if (inject==bad_offset) reply["offset"]=QStringLiteral("12");
                    if (inject==bad_hex) {
                        auto data = reply["data"].toString();
                        CHECK(!data.isEmpty());
                        data[0] = QChar('?');
                        reply["data"] = data;
                    }
                } else if (posts==2 && inject==changed_total) reply["total"]=QString::number(source.size()+1);
                return reply;
            };
            return ClipboardExchange::exchange(QString::number(server.scope),QString::number(fixture::revision),
                local,sending,post,[&]{return local;},
                [&](DWORD expected,bytes &out) {
                    CHECK(expected==local);
                    out = source;
                    return status::ok;
                },
                [&](const bytes &in,DWORD expected,DWORD &actual,auto allowed) {
                    CHECK(expected==local && allowed() && valid(in));
                    received = in;
                    actual = ++local;
                    return status::ok;
                },&spacing);
        }
    };

    void test_qt_peer() {
        fixture::reset();
        link_test link;
        link.source = record(kind::html,html);
        for (const auto &entry : {record(kind::rtf,rtf),record(kind::text,unicode(6200)),
                                  record(kind::png,png),record(kind::dib,bitmap(false))})
            link.source.insert(link.source.end(),entry.begin(),entry.end());
        CHECK(!JRClipDelayMs(false,false,40000));
        CHECK(JRClipDelayMs(true,false,40000)==180);
        CHECK(JRClipDelayMs(true,true,4000)>JRClipDelayMs(true,false,4000));
        CHECK(JRClipDelayMs(true,true,0)==6400);
        link.spacing = JRClipDelayMs(true,false,40000);
        const auto upload = link.run(true);
        CHECK(upload.state==status::ok && upload.remote==QString::number(fixture::revision));
        CHECK(link.posts==4 && link.server.writes==1);
        CHECK(link.run(false).state==status::omitted);
        GlobalFree(fixture::formats.at(origin()));
        fixture::formats.erase(origin());
        ++fixture::revision; // new copy of the content at the destination
        const auto download = link.run(false);
        CHECK(download.state==status::ok && download.local==link.local);
        CHECK(link.posts==3 && link.received==link.source);
        CHECK(link.pacedChunks==4);
        link.spacing=0;
        link.received.clear();
        const int before = fixture::clears;
        for (bool sending : {true,false}) {
            CHECK(link.run(sending,link_test::local_copy).state!=status::ok && link.posts==1);
            CHECK(link.run(sending,link_test::remote_copy).state==status::changed && link.posts==2);
            CHECK(link.run(sending,link_test::bad_offset).state!=status::ok && link.posts==1);
            std::exception_ptr failure;
            std::unique_ptr<QThread> worker(QThread::create([&] {
                try {
                    CHECK(link.run(sending,link_test::cancel).state!=status::ok && link.posts==1);
                } catch (...) { failure = std::current_exception(); }
            }));
            worker->start();
            CHECK(worker->wait(15000));
            if (failure) std::rethrow_exception(failure);
        }
        CHECK(link.run(false,link_test::bad_hex).state!=status::ok && link.posts==1);
        CHECK(link.run(false,link_test::changed_total).state!=status::ok && link.posts==2);
        CHECK(link.received.empty() && fixture::clears==before);
        clipboard_slot::expire(session);
        std::cout << "PASS Qt client/native host JSON exchange, bidirectional pacing, cancellation, changed copies and damaged replies\n";
    }

    // Record the generated transitions, never send keyboard input to a machine.
    void test_paste() {
        using C = WorkbenchChannel;
        std::vector<C::Input> sent;
        WorkbenchInputState input([&](const C::Input &item){ sent.push_back(item); });
        input.accept({C::Paste},false);
        CHECK(sent.empty());
        input.accept({C::Paste},true);
        input.release();
        CHECK(sent.size()==4);
        CHECK(sent[0].a==0xa2 && sent[0].b && sent[1].a=='V' && sent[1].b);
        CHECK(sent[2].a=='V' && !sent[2].b && sent[3].a==0xa2 && !sent[3].b);
        for (int ctrl : {0x11,0xa2,0xa3}) {
            input.accept({C::Key,ctrl,1,2},true);
            sent.clear();
            input.accept({C::Paste},true);
            CHECK(sent.size()==2 && sent[0].a=='V' && sent[1].a=='V');
            input.release();
            CHECK(sent.size()==3 && sent.back().a==ctrl && !sent.back().b);
        }
        for (auto held : {C::Input{C::Key,0x10,1,1},C::Input{C::Button,1,1}}) {
            input.accept(held,true);
            sent.clear();
            input.accept({C::Paste},true);
            CHECK(sent.empty());
            input.release();
        }
        std::cout << "PASS delayed paste shortcut, held Ctrl, other modifiers, mouse and view-only gates\n";
    }
#endif
}

int main(int argc, char **argv) {
#ifdef JRC_CLIP_QT
    QCoreApplication app(argc,argv);
#else
    (void)argc;
    (void)argv;
#endif
    try {
        test_local();
        test_transactions();
        test_formats();
        test_round_trip();
#ifdef JRC_CLIP_QT
        test_qt_peer();
        test_paste();
#endif
        fixture::reset();
        return 0;
    } catch (const std::exception &error) {
        fixture::reset();
        std::cerr << "FAIL clipboard test " << error.what() << '\n';
        return 1;
    }
}
