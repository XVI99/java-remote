#include "bounded_pacing.hpp"
#include "h264_encoder.hpp"
#include "sender_common.hpp"

#include <cstdio>
#include <vector>

namespace {
using namespace std::chrono_literals;
using Time = std::chrono::steady_clock;
void require(bool ok, const char *stage) { if (!ok) throw std::runtime_error(stage); }
rtc::message_vector packets(unsigned count, unsigned size = 1100) {
    rtc::message_vector result;
    for (unsigned i = 0; i < count; ++i) result.push_back(std::make_shared<rtc::Message>(size));
    return result;
}
void budgets(unsigned rate) {
    Time::time_point now{};
    probe::BoundedRtpPacer p(rate,[&]{return now;},[&](auto d){ now += d; });
    p.setGate([] {return true;});
    struct Event { Time::time_point time; std::size_t bytes; };
    std::vector<Event> events;
    for (unsigned au = 0; au < 30; ++au) {
        auto messages = packets(9 + au % 7);
        p.outgoing(messages,[&](auto m){ events.push_back({now,m->size()}); });
        require(messages.empty() && p.lastSent && p.lastAgeMs <= 300, "pacer retained AU or exceeded age");
        now += 10ms;
    }
    // Every contiguous emitted window, not only aggregate average. Endpoints
    // include the packet at both ends; burst capacity covers that convention.
    for (std::size_t i = 0; i < events.size(); ++i) {
        std::size_t bytes = 0;
        for (std::size_t j = i; j < events.size(); ++j) {
            bytes += events[j].bytes;
            const auto permitted = std::chrono::duration<double>(events[j].time-events[i].time).count() *
                                   static_cast<double>(p.budgetBps) / 8 + static_cast<double>(p.burstBytes);
            require(static_cast<double>(bytes) <= permitted + .001, "RTP token budget inequality failed");
        }
    }
    auto huge = packets(2049);
    const auto before = p.sentPackets;
    bool rejected = false;
    try { p.outgoing(huge,[](auto){}); } catch(const probe::SendBudgetError &) {rejected=true;}
    require(rejected && p.sentPackets == before, "oversized AU was partially sent");
    require(p.peakAuBytes <= probe::BoundedRtpPacer::absoluteBytes && p.peakAuPackets <= 2048,
            "bounded pacing exceeded byte/packet ceiling");
    std::printf("token budget %u: packets=%llu RTPbytes=%llu burst=%llu, all contiguous windows pass\n",rate,
        static_cast<unsigned long long>(p.sentPackets),static_cast<unsigned long long>(p.sentBytes),
        static_cast<unsigned long long>(p.burstBytes));
}
void cancellation() {
    Time::time_point now{};
    bool ready = true;
    unsigned delivered = 0;
    probe::BoundedRtpPacer p(500'000,[&]{return now;},[&](auto d){now += d;ready=false;});
    p.setGate([&]{return ready;});
    auto messages=packets(15);
    bool stopped=false;
    try {p.outgoing(messages,[&](auto){++delivered;});} catch(const probe::SendBudgetError &){stopped=true;}
    require(stopped && delivered <= 2, "pair/STOP gate did not cancel delayed packets");
    p.cancel();
    require(delivered <= 2, "cancel spawned trailing sends");
    probe::BoundedRtpPacer slow(500'000,[&]{return now;},[&](auto){now += 500ms;});
    slow.setGate([]{return true;});
    messages=packets(15); stopped=false; delivered=0;
    try {slow.outgoing(messages,[&](auto){++delivered;});} catch(const probe::SendBudgetError &){stopped=true;}
    require(stopped && delivered <= 2,"late wake sent expired AU packets");
    probe::KeyframeLimiter limiter;
    unsigned accepted=0;
    for (unsigned i=0;i<8000;++i) accepted += limiter.accept(Time::time_point{}+std::chrono::milliseconds(i));
    require(accepted==2 && limiter.accept(Time::time_point{}+8s),"PLI/FIR recovery window limiter failed");
}
void replacementAgeBudget() {
    auto config=std::make_shared<rtc::RtpPacketizationConfig>(123,"age-test",109,90'000);
    probe::VideoTrack media{nullptr,config,std::make_shared<std::atomic_bool>(false),nullptr};
    probe::AccessUnit unit{{0,0,0,1,0x65},0,true,0};
    unit.bytes.resize(20'000,0x7f);
    require(media.canSendFresh(unit,2'000'000,200ms),"fresh replacement should fit actual remaining age");
    require(!media.canSendFresh(unit,2'000'000,10ms),"slow encoder consumed budget but replacement was approved");
    require(!media.canSendFresh(unit,2'000'000,0ms)&&!media.canSendFresh(unit,2'000'000,-1ms),
            "expired replacement was approved before CONFIG");
    std::puts("actual post-encode remaining-age/packetized replacement budget passed without desktop/socket");
}
void timestamps() {
    probe::MfRuntime mf;
    const probe::VideoFormat format{640,360,30,2'000'000};
    probe::H264Encoder encoder(format,31);
    std::vector<std::uint8_t> nv12(format.nv12Bytes(),128);
    const std::vector<std::int64_t> pts{1'230'000,1'564'321,2'880'000,2'999'999,4'000'001,4'151'234};
    unsigned output=0;
    for(unsigned i=0;i<pts.size();++i) {
        for(const auto &au:encoder.encodeNv12At(nv12,i+400,pts[i],i==0)) {
            require(au.index == 400+output && au.pts == pts.at(output),"MF PTS replaced by frame number");
            ++output;
        }
    }
    require(output>=pts.size()-2,"insufficient irregular PTS outputs");
    bool rejected=false;
    try{encoder.encodeNv12At(nv12,999,pts.back(),false);}catch(const probe::EncoderError&){rejected=true;}
    require(rejected,"duplicate input PTS accepted");
    std::puts("MF irregular PTS, nonzero rebuild index/epoch, duplicate PTS rejection passed");
}
}
int main(){try{for(const auto rate:{2'000'000u,8'000'000u,30'000'000u})budgets(rate);cancellation();replacementAgeBudget();timestamps();return 0;}
catch(const std::exception&e){std::fprintf(stderr,"timing/pacing: %s\n",e.what());return 1;}}
