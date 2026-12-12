#include "FrameStore.hpp"
#include "WorkbenchChannel.hpp"
#include <cstring>
#include <climits>
extern "C" {
#include <libavutil/buffer.h>
#include <libavutil/frame.h>
#include <libavutil/hwcontext.h>
#include <libavutil/imgutils.h>
#include <libswscale/swscale.h>
}

#include "D3DTextureWriter.hpp"

namespace {
class Writer {
public:
    ~Writer(){
#ifdef Q_OS_WIN
        gpu.reset();
#endif
        sws_freeContext(converter);av_frame_free(&direct);av_frame_free(&download);av_buffer_unref(&pool);}
    bool publish(const AVFrame* original){
        if(!attached){attached=control.attach();if(!attached)return false;}
        if(!original)return false;
        if(original->hw_frames_ctx){
            if(!pool || pool->data!=original->hw_frames_ctx->data){
                if(download)av_frame_unref(download);
#ifdef Q_OS_WIN
                gpu.reset();textureFailed=false;
#endif
                av_buffer_unref(&pool);
                pool=av_buffer_ref(original->hw_frames_ctx);
                if(!pool)return false;
                directFailed=false;
            }
            const auto* context=reinterpret_cast<const AVHWFramesContext*>(pool->data);
#ifdef Q_OS_WIN
            if(!textureFailed && control.permitsTextures() && WorkbenchD3D::TextureWriter::supported(original,context)){
                if(!gpu || !gpu->matches(original)){
                    gpu=std::make_unique<WorkbenchD3D::TextureWriter>();
                    if(!gpu->open(original,context,control))gpu.reset();
                }
                if(gpu && gpu->publish(original,context,control)){
                    // A CPU generation, if any, is no longer advertised.
                    if(store){if(direct)av_frame_unref(direct);store.reset();}
                    return true;
                }
                gpu.reset();textureFailed=true;
            }else if(gpu){
                gpu.reset();
            }
#endif
            // Transfer into the claimed IPC slot rather than a temporary frame.
            // D3D11 may pad a 1440-line decoded surface to 1536 lines. Preserve
            // the allocation extent separately from its visible dimensions.
            if(!directFailed && context && context->format==AV_PIX_FMT_D3D11 &&
               (context->sw_format==AV_PIX_FMT_NV12 || context->sw_format==AV_PIX_FMT_P010LE) &&
               context->width>=original->width && context->height>=original->height &&
               context->width<=16384 && context->height<=16384){
                if(publishPixels(original,original,context->sw_format,context->width,context->height,true))return true;
                if(!directFailed)return false; // Back pressure: never copy a frame just to drop it.
            }
            if(!download)download=av_frame_alloc();
            if(!download)return false;
            if(download->width!=original->width || download->height!=original->height)av_frame_unref(download);
            if(av_hwframe_transfer_data(download,original,0)<0){
                av_frame_unref(download);
                return false;
            }
            return publishPixels(original,download,AVPixelFormat(download->format),download->width,download->height,false);
        }
#ifdef Q_OS_WIN
        gpu.reset();
#endif
        return publishPixels(original,original,AVPixelFormat(original->format),original->width,original->height,false);
    }
private:
    static void borrowed(void*, uint8_t*) {}
    bool publishPixels(const AVFrame* original,const AVFrame* frame,AVPixelFormat source,
                       int storageWidth,int storageHeight,bool useDirect){
        AVPixelFormat target=source;
        int format=0;
        switch(source){
        case AV_PIX_FMT_NV12:format=FrameStore::Nv12;break;
        case AV_PIX_FMT_P010LE:format=FrameStore::P010;break;
        case AV_PIX_FMT_YUV420P:case AV_PIX_FMT_YUVJ420P:format=FrameStore::Yuv420;target=AV_PIX_FMT_YUV420P;break;
        case AV_PIX_FMT_YUV420P10LE:format=FrameStore::Yuv420Ten;break;
        default:format=FrameStore::Bgra;target=AV_PIX_FMT_BGRA;break;
        }
        FrameStore::Layout layout;
        layout.width=frame->width;layout.height=frame->height;layout.format=format;
        if(layout.width<=0||layout.height<=0||layout.width>16384||layout.height>16384||
           original->crop_left>=size_t(layout.width)||original->crop_right>=size_t(layout.width)-original->crop_left||
           original->crop_top>=size_t(layout.height)||original->crop_bottom>=size_t(layout.height)-original->crop_top)return false;
        layout.colorSpace=original->colorspace;layout.colorTransfer=original->color_trc;
        layout.colorRange=format==FrameStore::Bgra?AVCOL_RANGE_JPEG:original->color_range;
        layout.left=int(original->crop_left);layout.top=int(original->crop_top);
        layout.visibleWidth=layout.width-int(original->crop_left+original->crop_right);
        layout.visibleHeight=layout.height-int(original->crop_top+original->crop_bottom);
        if(!store||!sameImage(store->header()->layout,layout)||
           allocatedWidth!=storageWidth||allocatedHeight!=storageHeight){
            layout.planes=av_pix_fmt_count_planes(target);
            int lines[4]{};
            if(layout.planes<1||layout.planes>3||av_image_fill_linesizes(lines,target,storageWidth)<0)return false;
            ptrdiff_t strides[4]{};
            for(int i=0;i<4;++i)strides[i]=(lines[i]+63)&~ptrdiff_t(63);
            size_t sizes[4]{};
            if(av_image_fill_plane_sizes(sizes,target,storageHeight,strides)<0)return false;
            size_t bytes=0;
            for(int i=0;i<layout.planes;++i){
                // Qt accepts a strided plane starting inside a scanline. Reserve
                // one guard row so a right-hand view still exposes height * stride
                // bytes inside *this* plane, even at the bottom of the canvas.
                const int rows=i?(layout.height+1)/2:layout.height;
                if(sizes[i]/size_t(strides[i])==size_t(rows)){
                    if(sizes[i]>size_t(INT_MAX)-size_t(strides[i]))return false;
                    sizes[i]+=size_t(strides[i]);
                }
                if(bytes>size_t(INT_MAX)-sizes[i])return false;
                layout.strides[i]=int(strides[i]);layout.offsets[i]=int(bytes);layout.sizes[i]=int(sizes[i]);bytes+=sizes[i];
            }
            const quint64 generation=FrameStore::nextGeneration();
            auto replacement=FrameStore::create(FrameStore::name(control.key(),generation),layout,int(bytes));
            if(!replacement)return false;
            if(direct)av_frame_unref(direct);
            store=std::move(replacement);
            allocatedWidth=storageWidth;
            allocatedHeight=storageHeight;
            control.setFrameSpecification(generation);
        }
        const int slot=store->acquireWrite();
        if(slot<0)return false;
        layout=store->header()->layout;
        uint8_t* destination[4]{};int strides[4]{};
        for(int i=0;i<layout.planes;++i){destination[i]=store->pixels(slot)+layout.offsets[i];strides[i]=layout.strides[i];}
        if(useDirect){
            // The reference is borrowed only for this synchronous transfer. It is
            // released before publish() so a retained reader cannot be overwritten.
            if(!direct)direct=av_frame_alloc();
            if(direct){
                direct->format=target;
                direct->width=layout.width;
                direct->height=layout.height;
                direct->buf[0]=av_buffer_create(destination[0],store->header()->bytes,borrowed,nullptr,0);
                for(int i=0;i<layout.planes;++i){
                    direct->data[i]=destination[i];direct->linesize[i]=strides[i];
                }
            }
            const bool ok=direct && direct->buf[0] && av_hwframe_transfer_data(direct,original,0)>=0
                       && direct->data[0]==destination[0] && direct->format==target;
            if(direct)av_frame_unref(direct);
            if(!ok){
                store->abandon(slot);
                directFailed=true; // retry the exact frame using FFmpeg's own buffer, once per pool
                return false;
            }
        }else if(format==FrameStore::Bgra){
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
    static bool sameImage(const FrameStore::Layout& a,const FrameStore::Layout& b){
        return a.width==b.width && a.height==b.height && a.format==b.format &&
               a.left==b.left && a.top==b.top && a.visibleWidth==b.visibleWidth &&
               a.visibleHeight==b.visibleHeight && a.colorSpace==b.colorSpace &&
               a.colorTransfer==b.colorTransfer && a.colorRange==b.colorRange;
    }
#ifdef Q_OS_WIN
    std::unique_ptr<WorkbenchD3D::TextureWriter> gpu;
    bool textureFailed=false;
#endif
    bool attached=false;
    AVBufferRef* pool=nullptr;
    int allocatedWidth=0,allocatedHeight=0;
    AVFrame* direct=nullptr;
    bool directFailed=false;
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
