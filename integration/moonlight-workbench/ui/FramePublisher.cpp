#include "FrameStore.hpp"
#include "WorkbenchChannel.hpp"
#include <cstring>
#include <climits>
extern "C" {
#include <libavutil/frame.h>
#include <libavutil/hwcontext.h>
#include <libavutil/imgutils.h>
#include <libswscale/swscale.h>
}

namespace {
class Writer {
public:
    ~Writer(){sws_freeContext(converter);av_frame_free(&download);}
    bool publish(const AVFrame* original){
        if(!attached){attached=control.attach();if(!attached)return false;}
        const AVFrame* frame=original;
        if(original->hw_frames_ctx){
            if(!download)download=av_frame_alloc();
            if(!download)return false;
            av_frame_unref(download);
            if(av_hwframe_transfer_data(download,original,0)<0)return false;
            if(av_frame_copy_props(download,original)<0)return false;
            frame=download;
        }
        auto source=AVPixelFormat(frame->format);
        AVPixelFormat target=source;
        int format=0;
        switch(source){
        case AV_PIX_FMT_NV12:format=FrameStore::Nv12;break;
        case AV_PIX_FMT_P010LE:format=FrameStore::P010;break;
        case AV_PIX_FMT_YUV420P:case AV_PIX_FMT_YUVJ420P:format=FrameStore::Yuv420;target=AV_PIX_FMT_YUV420P;break;
        case AV_PIX_FMT_YUV420P10LE:format=FrameStore::Yuv420Ten;break;
        default:format=FrameStore::Bgra;target=AV_PIX_FMT_BGRA;break;
        }
        const auto spec=FrameStore::specification(frame->width,frame->height,format);
        if(!store||spec!=specification){
            FrameStore::Layout layout;
            layout.width=frame->width;layout.height=frame->height;layout.format=format;
            if(layout.width<=0||layout.height<=0||layout.width>16384||layout.height>16384)return false;
            layout.planes=av_pix_fmt_count_planes(target);
            int lines[4]{};
            if(layout.planes<1||layout.planes>3||av_image_fill_linesizes(lines,target,layout.width)<0)return false;
            ptrdiff_t strides[4]{};
            for(int i=0;i<4;++i)strides[i]=(lines[i]+63)&~ptrdiff_t(63);
            size_t sizes[4]{};
            if(av_image_fill_plane_sizes(sizes,target,layout.height,strides)<0)return false;
            size_t bytes=0;
            for(int i=0;i<layout.planes;++i){
                if(sizes[i]>size_t(INT_MAX)||bytes>size_t(INT_MAX)-sizes[i])return false;
                layout.strides[i]=int(strides[i]);layout.offsets[i]=int(bytes);layout.sizes[i]=int(sizes[i]);bytes+=sizes[i];
            }
            layout.colorSpace=original->colorspace;layout.colorTransfer=original->color_trc;
            layout.colorRange=format==FrameStore::Bgra?AVCOL_RANGE_JPEG:original->color_range;
            layout.left=int(original->crop_left);layout.top=int(original->crop_top);
            layout.visibleWidth=layout.width-int(original->crop_left+original->crop_right);
            layout.visibleHeight=layout.height-int(original->crop_top+original->crop_bottom);
            if(layout.visibleWidth<1||layout.visibleHeight<1)return false;
            store=FrameStore::create(FrameStore::name(control.key(),spec),layout,int(bytes));
            if(!store)return false;
            specification=spec;
            control.setFrameSpecification(spec);
        }
        const int slot=store->acquireWrite();
        if(slot<0)return false;
        const auto& layout=store->header()->layout;
        uint8_t* destination[4]{};int strides[4]{};
        for(int i=0;i<layout.planes;++i){destination[i]=store->pixels(slot)+layout.offsets[i];strides[i]=layout.strides[i];}
        if(format==FrameStore::Bgra){
            converter=sws_getCachedContext(converter,frame->width,frame->height,source,frame->width,frame->height,
                                           target,SWS_BILINEAR,nullptr,nullptr,nullptr);
            if(!converter){store->abandon(slot);return false;}
            const int matrix=original->colorspace==AVCOL_SPC_BT2020_NCL||original->colorspace==AVCOL_SPC_BT2020_CL?SWS_CS_BT2020:
                             original->colorspace==AVCOL_SPC_BT709?SWS_CS_ITU709:SWS_CS_ITU601;
            const int* coefficients=sws_getCoefficients(matrix);
            sws_setColorspaceDetails(converter,coefficients,original->color_range==AVCOL_RANGE_JPEG,coefficients,1,0,1<<16,1<<16);
            if(sws_scale(converter,frame->data,frame->linesize,0,frame->height,destination,strides)!=frame->height){store->abandon(slot);return false;}
        }else{
            const uint8_t* planes[4]{frame->data[0],frame->data[1],frame->data[2],frame->data[3]};
            av_image_copy(destination,strides,planes,frame->linesize,target,frame->width,frame->height);
        }
        store->publish(slot);
        return true;
    }
private:
    WorkbenchChannel control;
    std::shared_ptr<FrameStore> store;
    quint64 specification=0;
    bool attached=false;
    AVFrame* download=nullptr;
    SwsContext* converter=nullptr;
};
}

bool publishWorkbenchFrame(const AVFrame* frame){
    if(qEnvironmentVariableIsEmpty("JRC_WORKBENCH_SESSION_KEY"))return false;
    if(qEnvironmentVariableIsEmpty("JRC_WORKBENCH_SHARED_FRAMES"))return false;
    static thread_local Writer writer;
    return writer.publish(frame);
}
