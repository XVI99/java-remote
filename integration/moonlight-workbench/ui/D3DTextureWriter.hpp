#pragma once

// Worker side. NV12 -> RGBA is a hardware video processor blit. Only the
// descriptor, slot number and a frame-ready signal cross the CPU boundary.
#ifdef Q_OS_WIN
#include "FrameStore.hpp"
#include "WorkbenchChannel.hpp"
#include <d3d11_1.h>
#include <dxgi1_2.h>
#include <wrl/client.h>
#include <array>
extern "C" {
#include <libavutil/hwcontext_d3d11va.h>
}

namespace WorkbenchD3D {
using Microsoft::WRL::ComPtr;

class TextureWriter {
    struct Surface {
        ComPtr<ID3D11Texture2D> texture;
        ComPtr<ID3D11VideoProcessorOutputView> view;
        ComPtr<IDXGIKeyedMutex> mutex;
        HANDLE handle=nullptr;
        ~Surface(){if(handle)CloseHandle(handle);}
    };
    struct DeviceLock {
        AVD3D11VADeviceContext* context;
        explicit DeviceLock(AVD3D11VADeviceContext* c):context(c){context->lock(context->lock_ctx);}
        ~DeviceLock(){context->unlock(context->lock_ctx);}
    };
public:
    static bool supported(const AVFrame* frame,const AVHWFramesContext* hw){
        if(!hw||!hw->device_ctx||hw->format!=AV_PIX_FMT_D3D11||hw->sw_format!=AV_PIX_FMT_NV12||
           !frame->data[0]||frame->width<2||frame->height<2||frame->width>8192||frame->height>8192||
           (frame->width&1)||(frame->height&1)||frame->width*frame->height>8294400||
           frame->crop_left>=size_t(frame->width)||frame->crop_right>=size_t(frame->width)-frame->crop_left||
           frame->crop_top>=size_t(frame->height)||frame->crop_bottom>=size_t(frame->height)-frame->crop_top)
            return false;
        // Preserve HDR, wide gamut and unusual matrices in the Qt Multimedia path.
        return (frame->colorspace==AVCOL_SPC_BT709 || frame->colorspace==AVCOL_SPC_UNSPECIFIED ||
                frame->colorspace==AVCOL_SPC_BT470BG || frame->colorspace==AVCOL_SPC_SMPTE170M) &&
               frame->color_trc!=AVCOL_TRC_SMPTE2084 && frame->color_trc!=AVCOL_TRC_ARIB_STD_B67;
    }

    bool matches(const AVFrame* frame)const{
        if(!store)return false;
        const auto& shape=store->header()->layout;
        return shape.width==frame->width && shape.height==frame->height &&
               shape.left==int(frame->crop_left) && shape.top==int(frame->crop_top) &&
               shape.visibleWidth==frame->width-int(frame->crop_left+frame->crop_right) &&
               shape.visibleHeight==frame->height-int(frame->crop_top+frame->crop_bottom) &&
               shape.colorSpace==frame->colorspace && shape.colorRange==frame->color_range;
    }

    bool open(const AVFrame* frame, const AVHWFramesContext* hw, WorkbenchChannel& channel){
        auto* d=static_cast<AVD3D11VADeviceContext*>(hw->device_ctx->hwctx);
        if(!d||!d->device||!d->video_device||!d->video_context||!d->lock||!d->unlock)return false;
        DeviceLock lock(d);
        auto* texture=reinterpret_cast<ID3D11Texture2D*>(frame->data[0]);
        D3D11_TEXTURE2D_DESC src{};
        texture->GetDesc(&src);
        if(src.Format!=DXGI_FORMAT_NV12||src.Width<UINT(frame->width)||src.Height<UINT(frame->height)||
           src.MipLevels!=1||src.ArraySize>256)return false;
        D3D11_VIDEO_PROCESSOR_CONTENT_DESC desc{};
        desc.InputFrameFormat=D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE;
        desc.InputWidth=src.Width;desc.InputHeight=src.Height;
        desc.OutputWidth=UINT(frame->width);desc.OutputHeight=UINT(frame->height);
        desc.InputFrameRate=desc.OutputFrameRate={UINT(qBound(1,channel.frameRate(),240)),1};
        desc.Usage=D3D11_VIDEO_USAGE_PLAYBACK_NORMAL;
        UINT flags=0;
        if(FAILED(d->video_device->CreateVideoProcessorEnumerator(&desc,&enumerator)) ||
           FAILED(enumerator->CheckVideoProcessorFormat(DXGI_FORMAT_NV12,&flags)) ||
           !(flags&D3D11_VIDEO_PROCESSOR_FORMAT_SUPPORT_INPUT) ||
           FAILED(enumerator->CheckVideoProcessorFormat(DXGI_FORMAT_R8G8B8A8_UNORM,&flags)) ||
           !(flags&D3D11_VIDEO_PROCESSOR_FORMAT_SUPPORT_OUTPUT) ||
           FAILED(d->video_device->CreateVideoProcessor(enumerator.Get(),0,&processor)))return false;

        FrameStore::Layout shape;
        shape.width=frame->width;shape.height=frame->height;shape.format=FrameStore::GpuRgba;
        shape.left=int(frame->crop_left);shape.top=int(frame->crop_top);
        shape.visibleWidth=frame->width-int(frame->crop_left+frame->crop_right);
        shape.visibleHeight=frame->height-int(frame->crop_top+frame->crop_bottom);
        shape.colorSpace=frame->colorspace;shape.colorRange=frame->color_range;
        generation=FrameStore::nextGeneration();
        store=FrameStore::create(FrameStore::name(channel.key(),generation),shape,0);
        if(!store)return false;
        D3D11_TEXTURE2D_DESC surface{};
        surface.Width=desc.OutputWidth;surface.Height=desc.OutputHeight;
        surface.MipLevels=surface.ArraySize=surface.SampleDesc.Count=1;
        surface.Format=DXGI_FORMAT_R8G8B8A8_UNORM;
        surface.Usage=D3D11_USAGE_DEFAULT;
        surface.BindFlags=D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;
        surface.MiscFlags=D3D11_RESOURCE_MISC_SHARED_NTHANDLE | D3D11_RESOURCE_MISC_SHARED_KEYEDMUTEX;
        D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC output{};
        output.ViewDimension=D3D11_VPOV_DIMENSION_TEXTURE2D;
        for(int index=0;index<FrameStore::TextureCount;++index){
            auto& slot=surfaces[index];
            ComPtr<IDXGIResource1> sharing;
            const auto name=store->textureName(index);
            if(FAILED(d->device->CreateTexture2D(&surface,nullptr,&slot.texture)) ||
               FAILED(slot.texture.As(&sharing)) || FAILED(slot.texture.As(&slot.mutex)) ||
               FAILED(d->video_device->CreateVideoProcessorOutputView(slot.texture.Get(),enumerator.Get(),&output,&slot.view)) ||
               FAILED(sharing->CreateSharedHandle(nullptr,DXGI_SHARED_RESOURCE_READ,
                                                  reinterpret_cast<LPCWSTR>(name.utf16()),&slot.handle)))return false;
        }
        auto* video=d->video_context;
        auto* proc=processor.Get();
        RECT rect{0,0,frame->width,frame->height};
        video->VideoProcessorSetStreamSourceRect(proc,0,TRUE,&rect);
        video->VideoProcessorSetStreamDestRect(proc,0,TRUE,&rect);
        video->VideoProcessorSetOutputTargetRect(proc,TRUE,&rect);
        video->VideoProcessorSetStreamFrameFormat(proc,0,D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE);
        video->VideoProcessorSetStreamAutoProcessingMode(proc,0,FALSE);
        D3D11_VIDEO_PROCESSOR_COLOR_SPACE input{},rgb{};
        input.YCbCr_Matrix=frame->colorspace==AVCOL_SPC_BT470BG||frame->colorspace==AVCOL_SPC_SMPTE170M ? 0 : 1;
        input.Nominal_Range=frame->color_range==AVCOL_RANGE_JPEG
            ? D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_0_255 : D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_16_235;
        rgb.Nominal_Range=D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_0_255;
        video->VideoProcessorSetStreamColorSpace(proc,0,&input);
        video->VideoProcessorSetOutputColorSpace(proc,&rgb);
        video->VideoProcessorSetOutputAlphaFillMode(proc,D3D11_VIDEO_PROCESSOR_ALPHA_FILL_MODE_OPAQUE,0);
        return true;
    }

    bool publish(const AVFrame* frame,const AVHWFramesContext* hw, WorkbenchChannel& channel){
        if(!store||store->rejected())return false;
        auto* d=static_cast<AVD3D11VADeviceContext*>(hw->device_ctx->hwctx);
        DeviceLock lock(d);
        auto* texture=reinterpret_cast<ID3D11Texture2D*>(frame->data[0]);
        const auto slice=reinterpret_cast<uintptr_t>(frame->data[1]);
        if(slice>=inputs.size())return false;
        auto& view=inputs[slice];
        if(!view || inputTextures[slice]!=texture){
            D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC input{};
            input.ViewDimension=D3D11_VPIV_DIMENSION_TEXTURE2D;
            input.Texture2D.ArraySlice=UINT(slice);
            view.Reset();
            if(FAILED(d->video_device->CreateVideoProcessorInputView(texture,enumerator.Get(),&input,&view)))return false;
            inputTextures[slice]=texture;
        }
        const int index=store->acquireWrite();
        if(index<0)return true; // a slow window must not back up the decoder
        auto& slot=surfaces[index];
        // AcquireSync timeout is a success-class HRESULT, so test for S_OK.
        const HRESULT acquired=slot.mutex->AcquireSync(0,4);
        if(acquired!=S_OK){
            store->abandon(index);
            // A transient hardware stall must not disable sharing for the
            // entire stream. Drop a late frame, but fail over on device loss.
            return acquired==WAIT_TIMEOUT && announced && ++timeouts<4;
        }
        timeouts=0;
        D3D11_VIDEO_PROCESSOR_STREAM stream{};
        stream.Enable=TRUE;stream.pInputSurface=view.Get();
        const auto result=d->video_context->VideoProcessorBlt(processor.Get(),slot.view.Get(),serial++,1,&stream);
        const auto released=slot.mutex->ReleaseSync(0);
        if(FAILED(result)||released!=S_OK){store->abandon(index);return false;}
        store->publish(index);
        if(!announced){
            channel.setFrameSpecification(generation);
            announced=true;
        }
        return true;
    }
private:
    std::shared_ptr<FrameStore> store;
    quint64 generation=0;
    bool announced=false;
    UINT serial=0;
    int timeouts=0;
    ComPtr<ID3D11VideoProcessorEnumerator> enumerator;
    ComPtr<ID3D11VideoProcessor> processor;
    std::array<Surface,FrameStore::TextureCount> surfaces;
    std::array<ComPtr<ID3D11VideoProcessorInputView>,256> inputs;
    std::array<ID3D11Texture2D*,256> inputTextures{};
};
}
#endif
