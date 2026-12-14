// Header-only regression test against the prepared capture service.
// Does not create an encoder, a desktop session, or any network sockets.
#include "jrc_adaptive_rate.hpp"
#include <cstdio>
#include <thread>
#include <vector>

#define CHECK(test) do { if (!(test)) { std::fprintf(stderr,"%d: %s\n",__LINE__,#test); return 1; } } while(false)

int main() {
    using namespace std::chrono_literals;
    const jrc::video_size original{2560,1440,60}, next{1280,720,30};
    jrc::live_format host;
    jrc::format_change request{host.observe().epoch,0,next};
    CHECK(request.epoch && !host.observe(&request).epoch && !host.waiting());
    host.started(original);
    CHECK(host.observe().actual == original && host.fps()==60 && !host.take());
    CHECK(jrc::wire_shards(1,20,3)==4 && jrc::wire_shards(1,0,3)==1);
    CHECK(jrc::wire_shards(51,20,3)==62 && jrc::wire_shards(50,20,3)==60);
    CHECK(jrc::packets_per_ms(83,1200,66,31308,60,1000,20)==22);
    CHECK(jrc::packets_per_ms(83,1200,43,20350,60,650,20)==8);
    CHECK(jrc::packets_per_ms(83,1200,1200,20350,60,650,20)==83);
    CHECK(jrc::packets_per_ms(83,1200,0,0,0,1000,20)==83);
    for(unsigned fps:{30,60,90,120,144})for(unsigned ratio:{200,650,900,1000})
        for(unsigned bytes:{512,1024,1200,1440})for(unsigned count=1;count<=1024;++count){
            auto original=100000/bytes;
            auto per=jrc::packets_per_ms(original,bytes,count,31*ratio,fps,ratio,20);
            auto groups=std::min(ratio<900?7u:4u,((ratio<900?350u:180u)+fps-1)/fps);
            CHECK(per>=1 && per<=original);
            CHECK(per==original || (count+per-1)/per<=groups);
        }
    std::puts("PASS frame pacing: 81920 packet, frame and congestion combinations");
    for (const auto bad : {jrc::video_size{1281,720,60}, {1280,719,60}, {0,0,30}, {8192,8192,60},
                           {1280,720,15}, {1280,720,240}, {2147483647,2147483647,60}}) {
        request.size=bad;
        CHECK(!host.observe(&request).epoch);
    }
    request.size=next;
    request.auto_kbps=100001;
    CHECK(!host.observe(&request).epoch);
    request.auto_kbps=5000;
    jrc::adaptive_rate rescue;
    CHECK(!rescue.request(99,32000,std::chrono::steady_clock::now()));
    CHECK(rescue.request(100,32000,std::chrono::steady_clock::now()));
    CHECK(rescue.requested.load()==3200 && rescue.scaled(5000,100)==1000);
    jrc::adaptive_rate rate;
    rate.audio_kbps=512;
    const auto limit=rate.video_ceiling(40000,20,0);
    CHECK(limit==30988 && rate.video_ceiling(40000,20,30000)==30000);
    CHECK(rate.request(650,3428,std::chrono::steady_clock::now()));
    CHECK(rate.scaled(limit,rate.ratio.load())==20142 && rate.requested.load()==2228);
    jrc::live_format other;
    other.started(original);
    CHECK(other.observe().epoch!=request.epoch && !other.observe(&request).epoch);
    ++request.serial;
    CHECK(!host.observe(&request).epoch);
    --request.serial;
    std::atomic<int> accepted{};
    std::vector<std::thread> senders;
    for (int i=0;i<16;i++) senders.emplace_back([&] { if (host.observe(&request).epoch) ++accepted; });
    for (auto &thread:senders) thread.join();
    auto report=host.observe();
    CHECK(accepted==1 && report.serial==1 && report.pending && !report.rejected && report.actual==original);
    CHECK(host.waiting() && host.take()->size==next && !host.waiting() && !host.take());
    CHECK(host.observe().pending);
    ++request.serial;
    CHECK(!host.observe(&request).epoch);
    host.finish(original); // Failed initial conversion must retain the old encoder and real dimensions.
    CHECK(!host.observe().budget_kbps && host.observe().rejected && !host.observe().pending && host.observe().actual==original);
    CHECK(!host.observe(&request).epoch); // Cooldown.
    std::this_thread::sleep_for(320ms);
    CHECK(host.observe(&request).pending && host.take()->size==next);
    host.finish(next);
    CHECK(host.fps()==30);
    report=host.observe();
    CHECK(report.budget_kbps==5000 && report.actual==next && !report.pending && !report.rejected && report.serial==2);
    std::this_thread::sleep_for(320ms);
    CHECK(!host.observe(&request).epoch); // Late duplicate.
    ++request.serial;
    report=host.observe(&request); // Redundant target still acknowledges without an encoder replacement.
    CHECK(report.epoch==request.epoch && report.serial==3 && !report.pending && !report.rejected && !host.take());
    std::puts("PASS live format session ownership, latest serial, concurrent requests, cooldown, failure and no-op");
}
