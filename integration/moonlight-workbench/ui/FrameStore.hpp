#pragma once

#include <QSharedMemory>
#include <QString>
#include <atomic>
#include <memory>
#include <new>
#include <limits>

// One decoded stream, shared read-only by all local display views. No files or network listener.
class FrameStore : public std::enable_shared_from_this<FrameStore> {
public:
    static constexpr int SlotCount=6;
    enum Format { Nv12=1, P010=2, Yuv420=3, Yuv420Ten=4, Bgra=5 };
    struct Layout {
        int width=0,height=0,format=0;
        int strides[3]{},offsets[3]{},sizes[3]{};
        int planes=0,colorSpace=0,colorTransfer=0,colorRange=0;
        int left=0,top=0,visibleWidth=0,visibleHeight=0;
    };
    struct Slot { std::atomic<quint32> state{0}; std::atomic<quint64> sequence{0}; };
    struct Header {
        quint32 magic=0x4a524633;
        quint32 bytes=0;
        Layout layout;
        Slot frameSlots[SlotCount];
        std::atomic<quint64> sequence{0};
    };
    static_assert(sizeof(Header)<=4096,"Frame metadata exceeds its reserved page");
    struct Lease {
        std::shared_ptr<FrameStore> store;
        int slot;
        Lease(std::shared_ptr<FrameStore> store,int slot):store(std::move(store)),slot(slot){}
        Lease(const Lease&)=delete;
        Lease& operator=(const Lease&)=delete;
        ~Lease(){store->header()->frameSlots[slot].state.store(0,std::memory_order_release);}
        const Layout& layout()const{return store->header()->layout;}
        uchar* data()const{return store->pixels(slot);}
    };
    static quint64 specification(int width,int height,int format) {
        return quint64(width) | (quint64(height)<<16) | (quint64(format)<<32);
    }
    static QString name(const QString& session,quint64 spec) {
        return session+QStringLiteral("-frames-")+QString::number(spec,16);
    }
    static std::shared_ptr<FrameStore> create(const QString& key,const Layout& layout,int bytes) {
        if(bytes<=0||bytes>(std::numeric_limits<int>::max()-4096)/SlotCount||!valid(layout,quint32(bytes))) return {};
        auto result=std::shared_ptr<FrameStore>(new FrameStore(key));
        if(!result->memory.create(4096+SlotCount*qsizetype(bytes)))return {};
        auto* header=new(result->memory.data()) Header{};
        header->bytes=quint32(bytes);
        header->layout=layout;
        return result;
    }
    static std::shared_ptr<FrameStore> attach(const QString& key) {
        auto result=std::shared_ptr<FrameStore>(new FrameStore(key));
        if(!result->memory.attach()||result->memory.size()<4096)return {};
        const auto* header=result->header();
        if(header->magic!=0x4a524633||!header->bytes||4096+SlotCount*quint64(header->bytes)>quint64(result->memory.size()))return {};
        if(!valid(header->layout,header->bytes))return {};
        return result;
    }
    int acquireWrite() {
        for(quint32 available:{0u,2u})for(int index=0;index<SlotCount;++index){
            auto state=available;
            if(header()->frameSlots[index].state.compare_exchange_strong(state,1,std::memory_order_acquire))return index;
        }
        return -1;
    }
    void publish(int index) {
        header()->frameSlots[index].sequence.store(++header()->sequence,std::memory_order_relaxed);
        header()->frameSlots[index].state.store(2,std::memory_order_release);
    }
    void abandon(int index){header()->frameSlots[index].state.store(0,std::memory_order_release);}
    std::shared_ptr<Lease> latest() {
        int latest=-1;quint64 sequence=0;
        for(int index=0;index<SlotCount;++index)if(header()->frameSlots[index].state.load(std::memory_order_acquire)==2){
            const auto candidate=header()->frameSlots[index].sequence.load();
            if(candidate>sequence){sequence=candidate;latest=index;}
        }
        if(latest<0)return {};
        quint32 ready=2;
        if(!header()->frameSlots[latest].state.compare_exchange_strong(ready,3,std::memory_order_acquire))return {};
        for(int index=0;index<SlotCount;++index)if(index!=latest){ready=2;header()->frameSlots[index].state.compare_exchange_strong(ready,0);}
        return std::make_shared<Lease>(shared_from_this(),latest);
    }
    uchar* pixels(int index){return static_cast<uchar*>(memory.data())+4096+index*header()->bytes;}
    Header* header(){return static_cast<Header*>(memory.data());}
private:
    static bool valid(const Layout& layout,quint32 bytes){
        if(layout.width<=0||layout.height<=0||layout.width>16384||layout.height>16384||layout.format<Nv12||layout.format>Bgra||
           layout.left<0||layout.top<0||layout.visibleWidth<=0||layout.visibleHeight<=0||
           qint64(layout.left)+layout.visibleWidth>layout.width||qint64(layout.top)+layout.visibleHeight>layout.height)return false;
        const int planes=layout.format==Bgra?1:(layout.format==Nv12||layout.format==P010)?2:3;
        if(layout.planes!=planes)return false;
        quint64 end=0;
        for(int plane=0;plane<planes;++plane){
            const int height=plane?(layout.height+1)/2:layout.height;
            const int width=layout.format==Bgra?layout.width*4:!plane?layout.width*((layout.format==P010||layout.format==Yuv420Ten)?2:1):
                            ((layout.width+1)/2)*(layout.format==Nv12?2:layout.format==P010?4:layout.format==Yuv420Ten?2:1);
            if(layout.strides[plane]<width||layout.offsets[plane]<0||quint64(layout.offsets[plane])<end||layout.sizes[plane]<=0||
               quint64(layout.sizes[plane])<quint64(layout.strides[plane])*height)return false;
            end=quint64(layout.offsets[plane])+quint64(layout.sizes[plane]);if(end>bytes)return false;
        }
        return true;
    }
    explicit FrameStore(const QString& key):memory(key){}
    QSharedMemory memory;
};
