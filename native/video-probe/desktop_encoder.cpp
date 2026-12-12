#include "desktop_encoder.hpp"
#include "sender_common.hpp"
#include "hardware_h264.hpp"
#include <algorithm>
#include <cstdio>
#include <deque>
#include <utility>

namespace probe {
struct DesktopEncoder::Impl {
    const VideoFormat format;
    const unsigned level;
    std::optional<hardware_encode::Config> hardwareConfig;
    std::unique_ptr<H264Encoder> sw;
    std::unique_ptr<hardware_encode::HardwareH264> hw;
    struct Input { std::int64_t pts; std::uint32_t index; };
    std::deque<Input> pending;
    std::int64_t lastPts=-1;
    Impl(VideoFormat f,unsigned l):format(f),level(l),sw(std::make_unique<H264Encoder>(f,l)){}
    explicit Impl(hardware_encode::Config config):format{config.width,config.height,config.fps,config.bitrate},level(config.level),
        hardwareConfig(config),hw(std::make_unique<hardware_encode::HardwareH264>(config)){}
    std::vector<AccessUnit> convert(std::vector<hardware_encode::EncodedUnit> units) {
        std::vector<AccessUnit> result;
        for(auto &unit:units) {
            if(pending.empty()||unit.pts100ns!=pending.front().pts)
                throw EncoderError("Hardware output PTS is not the oldest accepted capture sample");
            for(const auto nal:annexBNals(unit.annexB)) if((nal[0]&31)==7) {
                const auto size=avcSpsSize(nal);
                if(nal.size()<4||nal[1]!=0x42||(nal[2]&0x4f)!=0x40||nal[3]>level||
                    !fitsLevel(format,nal[3])||!size||size->width!=format.width||size->height!=format.height)
                    throw EncoderError("Hardware output exceeds actual negotiated H264 caps");
            }
            result.push_back({std::move(unit.annexB),pending.front().index,unit.idr,unit.pts100ns});
            pending.pop_front();
        }
        return result;
    }
};
DesktopEncoder::DesktopEncoder(std::unique_ptr<Impl> impl):impl_(std::move(impl)){}
DesktopEncoder::~DesktopEncoder()=default;
std::unique_ptr<DesktopEncoder> DesktopEncoder::software(VideoFormat format,unsigned level) {
    return std::unique_ptr<DesktopEncoder>(new DesktopEncoder(std::make_unique<Impl>(format,level)));
}
std::unique_ptr<DesktopEncoder> DesktopEncoder::physical(VideoFormat format,unsigned level,std::uint64_t sourceLuid,
    SourceRefresh refresh,const std::function<bool()> &cancelled) {
    // Preserve the proven production baseline: no implicit GPU promotion at30.
    // Only an explicit higher-FPS request opts into the hardware trial path.
    if(format.fps<=30)return software(format,level);
    if(!sourceAllowsFps(refresh,format.fps))
        throw UnsupportedPreset("Verified physical source refresh is unknown or below requested FPS");
    // Only exact1280x720 and1152x720 hardware surfaces passed the sustained
    // isolated matrix.1080p and smaller480p inputs can hang/remove the device:
    // never try those known-failing paths during a user session.
    const bool candidate = (format.width==1280 || format.width==1152) && format.height==720;
    if(!candidate) {
        if(format.fps>30)throw UnsupportedPreset("Exact aspect output is outside verified hardware surface envelope");
        return software(format,level);
    }
    try {
        unsigned attempts=0;
        for(const auto &transform:hardware_encode::enumerateHardwareH264()) {
            if(cancelled()) throw Stopped{};
            if(transform.hasAdapterLuid&&transform.adapterLuid!=sourceLuid)continue;
            if(++attempts>4)break;
            try {
                const hardware_encode::Config config{transform.clsid,sourceLuid,format.width,format.height,format.fps,
                                                     format.bitrate,level,500};
                // Initialize alone is not support. Verify actual generated NV12
                // output/SPS/PTS on the exact source-LUID device, then destroy
                // this probe so no preflight pixels or references can be sent.
                {
                    hardware_encode::HardwareH264 probe(config);
                    std::vector<std::uint8_t> nv12(format.nv12Bytes(),128);
                    bool idr=false;
                    for(unsigned i=0;i<4;++i) {
                        if(cancelled())throw Stopped{};
                        for(const auto &unit:probe.encodeNv12(nv12,frameTime(i,format.fps,kMfTimebase),i==0))idr|=unit.idr;
                    }
                    for(const auto &unit:probe.drain())idr|=unit.idr;
                    const auto &proof=probe.evidence();
                    if(!idr||!proof.deviceManagerBound||!proof.currentTypesValidated||!proof.spsValidated||
                        proof.currentBitrate!=format.bitrate||proof.currentFps!=format.fps)
                        throw EncoderError("Hardware preflight did not prove exact bound output");
                }
                if(cancelled())throw Stopped{};
                return std::unique_ptr<DesktopEncoder>(new DesktopEncoder(std::make_unique<Impl>(config)));
            } catch(const hardware_encode::Error &error) {
                std::fprintf(stderr,"hardware preset unavailable: %s\n",error.what());
            } catch(const EncoderError &error) {
                std::fprintf(stderr,"hardware preset verification: %s\n",error.what());
            }
        }
    } catch(const hardware_encode::Error &error) {
        std::fprintf(stderr,"hardware enumeration unavailable: %s\n",error.what());
    }
    if(format.fps>30)throw UnsupportedPreset("No verified adapter-matched hardware output for exact requested preset");
    return software(format,level); // explicit engine label; never high-FPS software fallback
}
std::unique_ptr<DesktopEncoder> DesktopEncoder::rebuild(VideoFormat format)const {
    if(format.width!=impl_->format.width||format.height!=impl_->format.height||format.fps!=impl_->format.fps||
        !fitsLevel(format,impl_->level))throw EncoderError("Live RATE cannot change negotiated geometry/FPS/level");
    if(!impl_->hardwareConfig)return software(format,impl_->level);
    auto config=*impl_->hardwareConfig;config.bitrate=format.bitrate;
    try{return std::unique_ptr<DesktopEncoder>(new DesktopEncoder(std::make_unique<Impl>(config)));}
    catch(const hardware_encode::Error &error){throw EncoderError(error.what());}
}
std::vector<AccessUnit> DesktopEncoder::encodeNv12At(std::span<const std::uint8_t> pixels,std::uint32_t index,
    std::int64_t pts,bool idr,bool awaitFirstOutput) {
    if(impl_->sw)return impl_->sw->encodeNv12At(pixels,index,pts,idr);
    if(pts<0||pts<=impl_->lastPts||impl_->pending.size()>=16)throw EncoderError("Invalid hardware in-flight input PTS");
    try {
        impl_->pending.push_back({pts,index});impl_->lastPts=pts;
        auto units=impl_->hw->encodeNv12(pixels,pts,idr);
        if(awaitFirstOutput&&units.empty())units=impl_->hw->pollOutput(200);
        return impl_->convert(std::move(units));
    } catch(const hardware_encode::Error &error){throw EncoderError(error.what());}
}
const char *DesktopEncoder::engine()const noexcept{return impl_->hw?"hardware-mf":"software-mf";}
} // namespace probe
