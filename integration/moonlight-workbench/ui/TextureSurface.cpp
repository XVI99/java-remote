#include "TextureSurface.hpp"
#include <QQuickWindow>
#include <QSGSimpleTextureNode>
#include <QSGRendererInterface>
#ifdef Q_OS_WIN
#include <QtQuick/qsgtexture_platform.h>
#include <d3d11_1.h>
#include <dxgi1_2.h>
#include <wrl/client.h>
#include <array>

namespace {
using Microsoft::WRL::ComPtr;
class TextureNode final: public QSGSimpleTextureNode {
    struct Shared {
        ComPtr<ID3D11Texture2D> texture;
        ComPtr<IDXGIKeyedMutex> mutex;
    };
public:
    bool open(QQuickWindow* window, const FrameStore::Lease& frame, const QSize& size){
        auto* renderer=window->rendererInterface();
        if(renderer->graphicsApi()!=QSGRendererInterface::Direct3D11)return false;
        auto* native=static_cast<ID3D11Device*>(renderer->getResource(window,QSGRendererInterface::DeviceResource));
        if(!native||FAILED(native->QueryInterface(IID_PPV_ARGS(&device))))return false;
        device->GetImmediateContext(&context);
        if(!context)return false;
        store=frame.store;
        extent=size;
        D3D11_TEXTURE2D_DESC desc{};
        for(int i=0;i<FrameStore::TextureCount;++i){
            const QString name=store->textureName(i);
            auto& slot=shared[i];
            if(FAILED(device->OpenSharedResourceByName(reinterpret_cast<LPCWSTR>(name.utf16()),
                       DXGI_SHARED_RESOURCE_READ,IID_PPV_ARGS(&slot.texture))) ||
               FAILED(slot.texture.As(&slot.mutex)))return false;
            slot.texture->GetDesc(&desc);
            if(desc.Width!=UINT(frame.layout().width)||desc.Height!=UINT(frame.layout().height)||
               desc.Format!=DXGI_FORMAT_R8G8B8A8_UNORM||desc.MipLevels!=1||desc.ArraySize!=1||
               desc.SampleDesc.Count!=1)return false;
        }
        // Qt retains its image across scene graph frames. A local crop keeps
        // the shared mutex free during presentation and while a window is hidden.
        desc.Width=UINT(size.width());desc.Height=UINT(size.height());
        desc.MiscFlags=0;
        desc.BindFlags=D3D11_BIND_SHADER_RESOURCE;
        desc.CPUAccessFlags=0;
        if(FAILED(device->CreateTexture2D(&desc,nullptr,&local)))return false;
        wrapped.reset(QNativeInterface::QSGD3D11Texture::fromNative(local.Get(),window,size));
        if(!wrapped)return false;
        setTexture(wrapped.get());
        setFiltering(QSGTexture::Linear);
        return true;
    }
    bool matches(const FrameStore::Lease& current,const QSize& size)const{
        return current.store==store && size==extent;
    }
    bool copy(const FrameStore::Lease& frame, const QRect& region, const QRectF& target){
        if(frame.slot<0||frame.slot>=FrameStore::TextureCount)return false;
        auto& slot=shared[frame.slot];
        const auto hr=slot.mutex->AcquireSync(0,5);
        if(hr!=S_OK){
            // Hold the last good image only for this same display. Never show
            // pixels from a previous screen after a tab or layout change.
            if(hr==WAIT_TIMEOUT && lastCrop==region && ++timeouts<4){
                setRect(target);
                return true;
            }
            return false;
        }
        timeouts=0;
        D3D11_BOX area{UINT(region.x()),UINT(region.y()),0,UINT(region.x()+region.width()),
                       UINT(region.y()+region.height()),1};
        context->CopySubresourceRegion(local.Get(),0,0,0,0,slot.texture.Get(),0,&area);
        if(slot.mutex->ReleaseSync(0)!=S_OK)return false;
        setRect(target);
        lastCrop=region;
        markDirty(DirtyMaterial);
        return true;
    }
private:
    QSize extent;
    QRect lastCrop;
    int timeouts=0;
    std::shared_ptr<FrameStore> store;
    ComPtr<ID3D11Device1> device;
    ComPtr<ID3D11DeviceContext> context;
    std::array<Shared,FrameStore::TextureCount> shared;
    ComPtr<ID3D11Texture2D> local;
    std::unique_ptr<QSGTexture> wrapped;
};
}
#endif

QSGNode* TextureSurface::updatePaintNode(QSGNode* old,UpdatePaintNodeData*){
    if(!lease || !window() || crop.isEmpty() || boundingRect().isEmpty()){
        delete old;
        return nullptr;
    }
#ifdef Q_OS_WIN
    std::unique_ptr<TextureNode> node(static_cast<TextureNode*>(old));
    auto& frame=*lease;
    if(frame.store->rejected())return nullptr;
    const QRect limits(0,0,frame.layout().width,frame.layout().height);
    if(!limits.contains(crop))return nullptr;
    if(node&&!node->matches(frame,crop.size()))node.reset();
    if(!node){
        node=std::make_unique<TextureNode>();
        if(!node->open(window(),frame,crop.size())){
            frame.store->rejectTextures();
            return nullptr;
        }
    }
    if(!node->copy(frame,crop,boundingRect())){
        frame.store->rejectTextures();
        return nullptr;
    }
    return node.release();
#else
    delete old;
    lease->store->rejectTextures();
    return nullptr;
#endif
}
