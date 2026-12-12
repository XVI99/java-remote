#include <windows.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mftransform.h>
#include <dxgi1_2.h>
#include <d3d11.h>
#include <wrl/client.h>
#include <cstdio>
using Microsoft::WRL::ComPtr;
int main() {
 HRESULT hr=CoInitializeEx(nullptr, COINIT_MULTITHREADED); std::printf("CoInitializeEx=0x%08lX\n",hr);
 hr=MFStartup(MF_VERSION); std::printf("MFStartup=0x%08lX\n",hr); if(FAILED(hr)) return 1;
 MFT_REGISTER_TYPE_INFO output{MFMediaType_Video, MFVideoFormat_H264};
 IMFActivate **list=nullptr; UINT32 count=0;
 const UINT32 flags=MFT_ENUM_FLAG_HARDWARE|MFT_ENUM_FLAG_SORTANDFILTER;
 hr=MFTEnumEx(MFT_CATEGORY_VIDEO_ENCODER,flags,nullptr,&output,&list,&count);
 std::printf("MFTEnumEx category=VIDEO_ENCODER output=H264 flags=0x%X hr=0x%08lX count=%u\n",flags,hr,count);
 for(UINT32 i=0;i<count;++i){ WCHAR *name=nullptr,*url=nullptr; UINT32 len=0; GUID clsid{}; UINT64 luid=0;
  auto n=list[i]->GetAllocatedString(MFT_FRIENDLY_NAME_Attribute,&name,&len);
  auto u=list[i]->GetAllocatedString(MFT_ENUM_HARDWARE_URL_Attribute,&url,&len);
  auto l=list[i]->GetUINT64(MFT_ENUM_ADAPTER_LUID,&luid);
  list[i]->GetGUID(MFT_TRANSFORM_CLSID_Attribute,&clsid); WCHAR c[64]{}; StringFromGUID2(clsid,c,64);
  std::printf("MFT[%u] name=%ls nameHr=0x%08lX clsid=%ls hardwareUrl=%ls urlHr=0x%08lX adapterLuid=%016llX luidHr=0x%08lX\n",i,name?name:L"",n,c,url?url:L"",u,luid,l);
  ComPtr<IMFTransform> mft; auto a=list[i]->ActivateObject(IID_PPV_ARGS(&mft)); std::printf(" ActivateObject=0x%08lX\n",a);
  CoTaskMemFree(name); CoTaskMemFree(url); list[i]->ShutdownObject(); list[i]->Release();
 }
 CoTaskMemFree(list);
 ComPtr<IDXGIFactory1> factory; hr=CreateDXGIFactory1(IID_PPV_ARGS(&factory)); std::printf("CreateDXGIFactory1=0x%08lX\n",hr);
 if(SUCCEEDED(hr)) for(UINT i=0;i<32;++i){ ComPtr<IDXGIAdapter1>a; hr=factory->EnumAdapters1(i,&a); if(hr==DXGI_ERROR_NOT_FOUND)break; if(FAILED(hr))break; DXGI_ADAPTER_DESC1 d{}; a->GetDesc1(&d);
  std::printf("DXGI[%u] name=%ls LUID=%08lX:%08lX vendor=%04X device=%04X flags=%X\n",i,d.Description,d.AdapterLuid.HighPart,d.AdapterLuid.LowPart,d.VendorId,d.DeviceId,d.Flags);
  ComPtr<ID3D11Device> device; D3D_FEATURE_LEVEL level{}; hr=D3D11CreateDevice(a.Get(),D3D_DRIVER_TYPE_UNKNOWN,nullptr,D3D11_CREATE_DEVICE_VIDEO_SUPPORT,nullptr,0,D3D11_SDK_VERSION,&device,&level,nullptr); std::printf(" D3D11CreateDevice=0x%08lX feature=%X\n",hr,level);
 }
 MFShutdown(); CoUninitialize(); return 0;
}
