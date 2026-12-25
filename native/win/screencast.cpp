// Helper of the module Video, a program of its own so that nothing in it can harm TeamSpeak. Records a screen or window
// and packs it, and the picture never leaves the graphics card on the way: that leaves the processor to games.
//   screencast screen|window|test <handle> h264|h265|av1 <preview width> <preview height> {<width> <height> <kbit/s> <pictures a second>}
// Up to three qualities are made of one recording. It writes pieces to its output:
//   what it is (1 byte: '0', '1', '2' a packed picture of that quality, 'P' a small picture), its age in milliseconds
//   and its length (4 bytes each, the small end first), then the data.
// It reads from its input: '0', '1' or '2' asks for a whole picture of that quality. When the input ends, so does it.
#define NOMINMAX
#include <initguid.h>
#include <windows.h>
#include <d3d11_4.h>
#include <d3dcompiler.h>
#include <dxgi1_2.h>
#include <mfapi.h>
#include <mferror.h>
#include <mfidl.h>
#include <mftransform.h>
#include <codecapi.h>
#include <icodecapi.h>
#include <roapi.h>
#include <winstring.h>
#define ____FIReference_1_boolean_INTERFACE_DEFINED__ // MinGW: for C++ it is the same type as the one of BYTE
#include <windows.graphics.capture.h>
#include <windows.graphics.capture.interop.h>
#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <io.h>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

namespace gc = ABI::Windows::Graphics::Capture;
namespace d3d = ABI::Windows::Graphics::DirectX::Direct3D11;
using ABI::Windows::Graphics::DirectX::DirectXPixelFormat_B8G8R8A8UIntNormalized;
using std::max;
using std::min;

// Not in MinGW's headers.
struct DxgiAccess : IUnknown {
    virtual HRESULT STDMETHODCALLTYPE GetInterface(REFIID id, void **out) = 0;
};
static const IID IID_DxgiAccess = {0xa9b3d012, 0x3df2, 0x4ee3, {0xb8, 0xd1, 0x86, 0x95, 0xf4, 0x57, 0xd3, 0xc1}};
extern "C" HRESULT WINAPI CreateDirect3D11DeviceFromDXGIDevice(IDXGIDevice *, IInspectable **);

template <class T> class Ref {
    T *p = nullptr;
public:
    Ref() = default;
    Ref(const Ref &o) : p(o.p) { if (p) p->AddRef(); }
    Ref(Ref &&o) noexcept : p(o.p) { o.p = nullptr; }
    ~Ref() { if (p) p->Release(); }
    Ref &operator=(Ref o) noexcept { std::swap(p, o.p); return *this; }
    T **out() { if (p) p->Release(); p = nullptr; return &p; }
    void **any() { return reinterpret_cast<void **>(out()); }
    T *get() const { return p; }
    T *operator->() const { return p; }
    explicit operator bool() const { return p != nullptr; }
};

struct Failed {
    const char *what;
    HRESULT code;
};
static void check(HRESULT r, const char *what) {
    if (FAILED(r)) throw Failed{what, r};
}

static LARGE_INTEGER frequency;
/** In units of 100 ns, the clock of the recordings. */
static long long now() {
    LARGE_INTEGER c;
    QueryPerformanceCounter(&c);
    return c.QuadPart / frequency.QuadPart * 10000000 + c.QuadPart % frequency.QuadPart * 10000000 / frequency.QuadPart;
}
static const long long SECOND = 10000000;

static void quit(int code) { // threads may be waiting for the driver
    fflush(stderr);
    TerminateProcess(GetCurrentProcess(), static_cast<UINT>(code));
}

static std::mutex output;
static void piece(char kind, long long recorded, const BYTE *a, size_t an, const BYTE *b, size_t bn) {
    std::lock_guard<std::mutex> hold(output);
    BYTE head[9];
    head[0] = static_cast<BYTE>(kind);
    UINT32 v[2] = {static_cast<UINT32>(max(0LL, (now() - recorded) / 10000)), static_cast<UINT32>(an + bn)};
    memcpy(head + 1, v, 8);
    fwrite(head, 1, 9, stdout);
    if (an) fwrite(a, 1, an, stdout);
    fwrite(b, 1, bn, stdout);
    if (fflush(stdout) != 0 || ferror(stdout)) quit(0); // nobody listens any more
}

static Ref<ID3D11Device> device;
static Ref<ID3D11DeviceContext> context;
static Ref<ID3D11VideoDevice> video;
static Ref<ID3D11VideoContext> videoContext;

static Ref<ID3D11Texture2D> texture(int w, int h, DXGI_FORMAT format, UINT bind, D3D11_USAGE usage = D3D11_USAGE_DEFAULT, UINT access = 0) {
    D3D11_TEXTURE2D_DESC d = {};
    d.Width = static_cast<UINT>(w);
    d.Height = static_cast<UINT>(h);
    d.MipLevels = d.ArraySize = d.SampleDesc.Count = 1;
    d.Format = format;
    d.BindFlags = bind;
    d.Usage = usage;
    d.CPUAccessFlags = access;
    Ref<ID3D11Texture2D> t;
    check(device->CreateTexture2D(&d, nullptr, t.out()), "texture");
    return t;
}

// ---- small programs for the graphics card

/** One direction after the other. Drivers leave out thin lines when they make a picture smaller. */
static const char *SCALE = R"(
Texture2D<float4> from : register(t0);
RWTexture2D<unorm float4> to : register(u0);
cbuffer C : register(b0) { uint2 direction; uint size; uint target; };
float weight(float x) {
    x = abs(x);
    return x < 1 ? (1.5 * x - 2.5) * x * x + 1 : x < 2 ? ((-0.5 * x + 2.5) * x - 4) * x + 2 : 0;
}
[numthreads(8, 8, 1)] void main(uint3 id : SV_DispatchThreadID) {
    uint n = dot(id.xy, direction);
    if (n >= target) return;
    float scale = size / (float) target, wide = max(scale, 1);
    float middle = (n + 0.5) * scale - 0.5;
    float3 sum = 0;
    float all = 0;
    for (int i = (int) ceil(middle - 2 * wide); i <= (int) floor(middle + 2 * wide); i++) {
        float w = weight((i - middle) / wide);
        uint2 at = id.xy * (1 - direction) + direction * (uint) clamp(i, 0, (int) size - 1);
        sum += w * from[at].rgb;
        all += w;
    }
    to[id.xy] = float4(saturate(sum / all), 1);
}
)";

static const char *COMPARE = R"(
Texture2D<float4> a : register(t0);
Texture2D<float4> b : register(t1);
RWByteAddressBuffer result : register(u0);
[numthreads(8, 8, 1)] void main(uint3 id : SV_DispatchThreadID) {
    if (any(a[id.xy].rgb != b[id.xy].rgb)) result.Store(0, 1);
}
)";

/** Nothing if this Windows cannot make it. */
static Ref<ID3D11ComputeShader> program(const char *text) {
    static auto compile = reinterpret_cast<pD3DCompile>(reinterpret_cast<void *>(GetProcAddress(LoadLibraryW(L"d3dcompiler_47.dll"), "D3DCompile")));
    Ref<ID3D11ComputeShader> made;
    Ref<ID3DBlob> code, said;
    if (compile && device->GetFeatureLevel() >= D3D_FEATURE_LEVEL_11_0) {
        if (SUCCEEDED(compile(text, strlen(text), nullptr, nullptr, nullptr, "main", "cs_5_0", 0, 0, code.out(), said.out()))) {
            device->CreateComputeShader(code->GetBufferPointer(), code->GetBufferSize(), nullptr, made.out());
        } else if (said) {
            fprintf(stderr, "%s\n", static_cast<const char *>(said->GetBufferPointer()));
        }
    }
    return made;
}

static void compute(ID3D11ComputeShader *what, ID3D11Resource *a, ID3D11Resource *b, ID3D11UnorderedAccessView *to, int w, int h) {
    Ref<ID3D11ShaderResourceView> views[2];
    check(device->CreateShaderResourceView(a, nullptr, views[0].out()), "view");
    if (b) check(device->CreateShaderResourceView(b, nullptr, views[1].out()), "view");
    ID3D11ShaderResourceView *in[2] = {views[0].get(), views[1].get()}, *none[2] = {};
    ID3D11UnorderedAccessView *nothing = nullptr;
    context->CSSetShader(what, nullptr, 0);
    context->CSSetShaderResources(0, 2, in);
    context->CSSetUnorderedAccessViews(0, 1, &to, nullptr);
    context->Dispatch(static_cast<UINT>(w + 7) / 8, static_cast<UINT>(h + 7) / 8, 1);
    context->CSSetShaderResources(0, 2, none);
    context->CSSetUnorderedAccessViews(0, 1, &nothing, nullptr);
}

/** Makes pictures smaller or larger without losing thin lines. */
class Scaler {
    Ref<ID3D11ComputeShader> shader = program(SCALE);
    Ref<ID3D11Buffer> numbers;
    Ref<ID3D11Texture2D> half, whole;
    int cw = 0, ch = 0, w = 0, h = 0;

    void one(ID3D11Texture2D *from, ID3D11Texture2D *to, UINT x, UINT y, int size, int target) {
        UINT v[4] = {x, y, static_cast<UINT>(size), static_cast<UINT>(target)};
        context->UpdateSubresource(numbers.get(), 0, nullptr, v, 0, 0);
        ID3D11Buffer *b = numbers.get();
        context->CSSetConstantBuffers(0, 1, &b);
        Ref<ID3D11UnorderedAccessView> view;
        check(device->CreateUnorderedAccessView(to, nullptr, view.out()), "scaling");
        compute(shader.get(), from, nullptr, view.get(), x ? target : w, x ? ch : target);
    }
public:
    explicit operator bool() const { return static_cast<bool>(shader); }

    ID3D11Texture2D *scale(ID3D11Texture2D *from, int fromW, int fromH, int toW, int toH) {
        if (!numbers) {
            D3D11_BUFFER_DESC d = {16, D3D11_USAGE_DEFAULT, D3D11_BIND_CONSTANT_BUFFER, 0, 0, 0};
            check(device->CreateBuffer(&d, nullptr, numbers.out()), "scaling");
        }
        if (cw != fromW || ch != fromH || w != toW || h != toH) {
            cw = fromW;
            ch = fromH;
            w = toW;
            h = toH;
            UINT bind = D3D11_BIND_UNORDERED_ACCESS | D3D11_BIND_SHADER_RESOURCE | D3D11_BIND_RENDER_TARGET;
            half = texture(w, ch, DXGI_FORMAT_R8G8B8A8_UNORM, bind);
            whole = texture(w, h, DXGI_FORMAT_R8G8B8A8_UNORM, bind);
        }
        one(from, half.get(), 1, 0, cw, w);
        one(half.get(), whole.get(), 0, 1, ch, h);
        return whole.get();
    }
};

/** Windows often records the same picture again and again. */
class Comparer {
    Ref<ID3D11ComputeShader> shader = program(COMPARE);
    Ref<ID3D11Buffer> result, readable;
    Ref<ID3D11UnorderedAccessView> view;
    Ref<ID3D11Texture2D> before;
    D3D11_TEXTURE2D_DESC size = {};
    bool asked = false;
public:
    enum Answer { SAME, OTHER, LATER };

    /** Compares with the last one that was given here. Nothing happens if there is no answer yet. */
    void ask(ID3D11Texture2D *picture) {
        if (asked) return;
        asked = true;
        if (!shader) return; // then every picture counts as another one
        D3D11_TEXTURE2D_DESC d;
        picture->GetDesc(&d);
        if (!result) {
            D3D11_BUFFER_DESC b = {4, D3D11_USAGE_DEFAULT, D3D11_BIND_UNORDERED_ACCESS, 0, D3D11_RESOURCE_MISC_BUFFER_ALLOW_RAW_VIEWS, 0};
            check(device->CreateBuffer(&b, nullptr, result.out()), "comparing");
            D3D11_UNORDERED_ACCESS_VIEW_DESC v = {};
            v.Format = DXGI_FORMAT_R32_TYPELESS;
            v.ViewDimension = D3D11_UAV_DIMENSION_BUFFER;
            v.Buffer = {0, 1, D3D11_BUFFER_UAV_FLAG_RAW};
            check(device->CreateUnorderedAccessView(result.get(), &v, view.out()), "comparing");
            b = {4, D3D11_USAGE_STAGING, 0, D3D11_CPU_ACCESS_READ, 0, 0};
            check(device->CreateBuffer(&b, nullptr, readable.out()), "comparing");
        }
        bool other = !before || d.Width != size.Width || d.Height != size.Height;
        UINT start[4] = {other ? 1u : 0u, 0, 0, 0};
        context->ClearUnorderedAccessViewUint(view.get(), start);
        if (other) {
            size = d;
            before = texture(static_cast<int>(d.Width), static_cast<int>(d.Height), d.Format, D3D11_BIND_SHADER_RESOURCE);
        } else {
            compute(shader.get(), picture, before.get(), view.get(), static_cast<int>(d.Width), static_cast<int>(d.Height));
        }
        context->CopyResource(before.get(), picture);
        context->CopyResource(readable.get(), result.get());
        context->Flush();
    }

    Answer answer(bool wait) {
        if (!asked) return LATER;
        if (!shader) {
            asked = false;
            return OTHER;
        }
        D3D11_MAPPED_SUBRESOURCE m;
        if (FAILED(context->Map(readable.get(), 0, D3D11_MAP_READ, wait ? 0 : D3D11_MAP_FLAG_DO_NOT_WAIT, &m))) return LATER;
        bool other = *static_cast<const UINT *>(m.pData) != 0;
        context->Unmap(readable.get(), 0);
        asked = false;
        return other ? OTHER : SAME;
    }
};

/** Makes a picture fit into another size, in the colours that video uses. */
class Converter {
    Scaler scaler;
    Ref<ID3D11VideoProcessorEnumerator> kinds;
    Ref<ID3D11VideoProcessor> processor;
    int fromW = 0, fromH = 0, rate;
public:
    const int w, h;
    Converter(int w, int h, int rate) : rate(rate), w(w), h(h) {}

    /** @param cw,ch the part of it that is used */
    void convert(ID3D11Texture2D *from, int cw, int ch, ID3D11Texture2D *to) {
        D3D11_TEXTURE2D_DESC d;
        from->GetDesc(&d);
        cw = max(1, min(cw, static_cast<int>(d.Width)));
        ch = max(1, min(ch, static_cast<int>(d.Height)));
        double scale = min(w / static_cast<double>(cw), h / static_cast<double>(ch));
        int tw = min(w, static_cast<int>(cw * scale / 2 + 0.5) * 2), th = min(h, static_cast<int>(ch * scale / 2 + 0.5) * 2);
        tw = w - tw < 4 ? w : max(2, tw); // only rounding
        th = h - th < 4 ? h : max(2, th);
        if (scaler && (abs(tw - cw) > 1 || abs(th - ch) > 1)) {
            from = scaler.scale(from, cw, ch, tw, th);
            cw = tw;
            ch = th;
            from->GetDesc(&d);
        }
        if (static_cast<int>(d.Width) != fromW || static_cast<int>(d.Height) != fromH) {
            fromW = static_cast<int>(d.Width);
            fromH = static_cast<int>(d.Height);
            D3D11_VIDEO_PROCESSOR_CONTENT_DESC c = {};
            c.InputFrameFormat = D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE;
            c.InputFrameRate = c.OutputFrameRate = {static_cast<UINT>(rate), 1};
            c.InputWidth = d.Width;
            c.InputHeight = d.Height;
            c.OutputWidth = static_cast<UINT>(w);
            c.OutputHeight = static_cast<UINT>(h);
            c.Usage = D3D11_VIDEO_USAGE_OPTIMAL_QUALITY;
            check(video->CreateVideoProcessorEnumerator(&c, kinds.out()), "converter");
            check(video->CreateVideoProcessor(kinds.get(), 0, processor.out()), "converter");
            D3D11_VIDEO_PROCESSOR_COLOR_SPACE in = {}, out = {};
            in.RGB_Range = 0; // everything from 0 to 255
            out.YCbCr_Matrix = 0; // BT.601, as the other ways to pack do it
            out.Nominal_Range = D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_16_235;
            videoContext->VideoProcessorSetStreamColorSpace(processor.get(), 0, &in);
            videoContext->VideoProcessorSetOutputColorSpace(processor.get(), &out);
            videoContext->VideoProcessorSetStreamFrameFormat(processor.get(), 0, D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE);
            videoContext->VideoProcessorSetStreamAutoProcessingMode(processor.get(), 0, FALSE); // no "improving" by the driver
            D3D11_VIDEO_COLOR black = {};
            black.RGBA = {0, 0, 0, 1};
            videoContext->VideoProcessorSetOutputBackgroundColor(processor.get(), FALSE, &black);
        }
        RECT source = {0, 0, cw, ch};
        RECT target = {(w - tw) / 4 * 2, (h - th) / 4 * 2, (w - tw) / 4 * 2 + tw, (h - th) / 4 * 2 + th};
        videoContext->VideoProcessorSetStreamSourceRect(processor.get(), 0, TRUE, &source);
        videoContext->VideoProcessorSetStreamDestRect(processor.get(), 0, TRUE, &target);
        D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC i = {};
        i.ViewDimension = D3D11_VPIV_DIMENSION_TEXTURE2D;
        D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC o = {};
        o.ViewDimension = D3D11_VPOV_DIMENSION_TEXTURE2D;
        Ref<ID3D11VideoProcessorInputView> input;
        Ref<ID3D11VideoProcessorOutputView> result;
        check(video->CreateVideoProcessorInputView(from, kinds.get(), &i, input.out()), "converter input");
        check(video->CreateVideoProcessorOutputView(to, kinds.get(), &o, result.out()), "converter output");
        D3D11_VIDEO_PROCESSOR_STREAM s = {};
        s.Enable = TRUE;
        s.pInputSurface = input.get();
        check(videoContext->VideoProcessorBlt(processor.get(), result.get(), 0, 1, &s), "converting");
    }
};

struct Codec {
    GUID type;
    int kind; // 4, 5: H.264, H.265, where every picture is made of parts with a mark in front; 0
};

/** One quality. */
class Layer {
    static const int TEXTURES = 8;
    const char kind;
    const int rate;
    Converter converter;
    Ref<IMFTransform> encoder;
    Ref<IMFMediaEventGenerator> events;
    Ref<ICodecAPI> settings;
    std::vector<Ref<ID3D11Texture2D>> pictures;
    int current = -1;
    std::vector<BYTE> head;
    const Codec codec;
    std::mutex times;
    std::vector<std::pair<LONGLONG, LONGLONG>> recorded; // time in the video, time on the clock
    LONGLONG at = 0;

    void set(const GUID &what, UINT32 value) {
        VARIANT v;
        VariantInit(&v);
        v.vt = VT_UI4;
        v.ulVal = value;
        settings->SetValue(&what, &v); // not every driver knows everything
    }

    void setBool(const GUID &what) {
        VARIANT v;
        VariantInit(&v);
        v.vt = VT_BOOL;
        v.boolVal = VARIANT_TRUE;
        settings->SetValue(&what, &v);
    }

    void open(IMFTransform *t, IMFDXGIDeviceManager *manager, int kilobits) {
        Ref<IMFAttributes> a;
        check(t->GetAttributes(a.out()), "attributes");
        check(a->SetUINT32(MF_TRANSFORM_ASYNC_UNLOCK, TRUE), "unlock");
        check(t->QueryInterface(IID_ICodecAPI, settings.any()), "settings");
        check(t->QueryInterface(IID_IMFMediaEventGenerator, events.any()), "events");
        check(t->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, reinterpret_cast<ULONG_PTR>(manager)), "manager");
        // The other modes always send as much as they may, even if hardly anything moves, or leave out pictures.
        set(CODECAPI_AVEncCommonRateControlMode, eAVEncCommonRateControlMode_UnconstrainedVBR);
        set(CODECAPI_AVEncCommonMeanBitRate, static_cast<UINT32>(kilobits) * 1000);
        setBool(CODECAPI_AVLowLatencyMode);
        set(CODECAPI_AVEncMPVGOPSize, static_cast<UINT32>(2 * rate));
        set(CODECAPI_AVEncMPVDefaultBPictureCount, 0);
        for (int in = 0; in < 2; in++) { // the output first
            Ref<IMFMediaType> m;
            check(MFCreateMediaType(m.out()), "type");
            m->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
            m->SetGUID(MF_MT_SUBTYPE, in ? MFVideoFormat_NV12 : codec.type);
            MFSetAttributeSize(m.get(), MF_MT_FRAME_SIZE, static_cast<UINT32>(converter.w), static_cast<UINT32>(converter.h));
            MFSetAttributeRatio(m.get(), MF_MT_FRAME_RATE, static_cast<UINT32>(rate), 1);
            MFSetAttributeRatio(m.get(), MF_MT_PIXEL_ASPECT_RATIO, 1, 1);
            m->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
            if (!in) {
                m->SetUINT32(MF_MT_AVG_BITRATE, static_cast<UINT32>(kilobits) * 1000);
                if (codec.kind == 4) m->SetUINT32(MF_MT_MPEG2_PROFILE, eAVEncH264VProfile_High);
            }
            check(in ? t->SetInputType(0, m.get(), 0) : t->SetOutputType(0, m.get(), 0), in ? "input type" : "output type");
        }
        Ref<IMFMediaType> really;
        UINT32 size = 0;
        if (SUCCEEDED(t->GetOutputCurrentType(0, really.out())) && SUCCEEDED(really->GetBlobSize(MF_MT_MPEG_SEQUENCE_HEADER, &size)) && size > 0) {
            head.resize(size);
            really->GetBlob(MF_MT_MPEG_SEQUENCE_HEADER, head.data(), size, nullptr);
        }
        check(t->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0), "begin");
        check(t->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0), "start");
    }

    /** Whether it says how to unpack what follows, which whoever begins to watch here needs. */
    bool hasHead(const BYTE *d, size_t n) const {
        for (size_t i = 0; i + 3 < n && i < 4096; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
                int type = codec.kind == 4 ? d[i + 3] & 31 : d[i + 3] >> 1 & 63;
                if (type == (codec.kind == 4 ? 7 : 33)) return true;
            }
        }
        return false;
    }

    void give() {
        MFT_OUTPUT_DATA_BUFFER b = {};
        DWORD status = 0;
        MFT_OUTPUT_STREAM_INFO info = {};
        encoder->GetOutputStreamInfo(0, &info);
        Ref<IMFSample> own;
        if (!(info.dwFlags & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES))) {
            Ref<IMFMediaBuffer> space;
            check(MFCreateSample(own.out()), "sample");
            check(MFCreateMemoryBuffer(max<DWORD>(info.cbSize, 4 << 20), space.out()), "buffer");
            own->AddBuffer(space.get());
            b.pSample = own.get();
        }
        HRESULT r = encoder->ProcessOutput(0, 1, &b, &status);
        if (b.pEvents) b.pEvents->Release();
        if (r == MF_E_TRANSFORM_STREAM_CHANGE) {
            Ref<IMFMediaType> m;
            check(encoder->GetOutputAvailableType(0, 0, m.out()), "new type");
            check(encoder->SetOutputType(0, m.get(), 0), "new type");
            return;
        }
        check(r, "packing");
        Ref<IMFSample> sample;
        if (own) sample = own; else *sample.out() = b.pSample;
        Ref<IMFMediaBuffer> buffer;
        check(sample->ConvertToContiguousBuffer(buffer.out()), "buffer");
        LONGLONG time = 0;
        sample->GetSampleTime(&time);
        UINT32 key = FALSE;
        sample->GetUINT32(MFSampleExtension_CleanPoint, &key);
        long long begun = now();
        {
            std::lock_guard<std::mutex> hold(times);
            while (!recorded.empty() && recorded.front().first <= time) {
                begun = recorded.front().second;
                recorded.erase(recorded.begin());
            }
        }
        BYTE *data;
        DWORD length;
        check(buffer->Lock(&data, nullptr, &length), "buffer");
        bool missing = key && codec.kind && !head.empty() && !hasHead(data, length);
        piece(kind, begun, head.data(), missing ? head.size() : 0, data, length);
        buffer->Unlock();
    }

public:
    std::atomic<int> wants{0};
    std::atomic<bool> whole{false};
    bool has = true; // the newest picture
    long long due = 0, given = 0;

    long long period() const { return SECOND / rate; }
    long long again() const { return SECOND / min(rate, 30); }

    Layer(char kind, int w, int h, int kilobits, int rate, const Codec &codec, IMFDXGIDeviceManager *manager)
            : kind(kind), rate(rate), converter(w, h, rate), codec(codec) {
        for (int i = 0; i < TEXTURES; i++) pictures.push_back(texture(w, h, DXGI_FORMAT_NV12, D3D11_BIND_RENDER_TARGET));
        MFT_REGISTER_TYPE_INFO in = {MFMediaType_Video, MFVideoFormat_NV12}, out = {MFMediaType_Video, codec.type};
        IMFActivate **all = nullptr;
        UINT32 count = 0;
        check(MFTEnumEx(MFT_CATEGORY_VIDEO_ENCODER, MFT_ENUM_FLAG_HARDWARE | MFT_ENUM_FLAG_SORTANDFILTER, &in, &out, &all, &count), "encoders");
        Failed last = {"no encoder", E_NOTIMPL};
        for (UINT32 i = 0; i < count && !encoder; i++) {
            try {
                Ref<IMFTransform> t;
                check(all[i]->ActivateObject(IID_IMFTransform, t.any()), "activation");
                open(t.get(), manager, kilobits);
                encoder = t;
            } catch (const Failed &f) { // it may belong to another graphics card
                last = f;
                all[i]->ShutdownObject();
            }
        }
        for (UINT32 i = 0; i < count; i++) all[i]->Release();
        CoTaskMemFree(all);
        if (!encoder) throw last;
    }

    /** On a thread of its own. */
    void run() {
        try {
            while (true) {
                Ref<IMFMediaEvent> e;
                check(events->GetEvent(0, e.out()), "event");
                MediaEventType type = MEUnknown;
                e->GetType(&type);
                if (type == METransformNeedInput) {
                    wants++;
                } else if (type == METransformHaveOutput) {
                    give();
                } else if (type == MEError) {
                    HRESULT r = E_FAIL;
                    e->GetStatus(&r);
                    check(FAILED(r) ? r : E_FAIL, "encoder");
                }
            }
        } catch (const Failed &f) {
            fprintf(stderr, "%s failed: 0x%08lx\n", f.what, static_cast<unsigned long>(f.code));
            quit(1);
        }
    }

    /** @param from null: the picture before once more. @return false if it cannot take one now */
    bool add(ID3D11Texture2D *from, int cw, int ch, long long when) {
        if (wants <= 0 || (!from && current < 0)) return false;
        if (from) {
            current = (current + 1) % TEXTURES;
            converter.convert(from, cw, ch, pictures[static_cast<size_t>(current)].get());
        }
        Ref<IMFMediaBuffer> buffer;
        Ref<IMFSample> sample;
        check(MFCreateDXGISurfaceBuffer(IID_ID3D11Texture2D, pictures[static_cast<size_t>(current)].get(), 0, FALSE, buffer.out()), "surface");
        Ref<IMF2DBuffer> flat;
        DWORD length = 0;
        if (SUCCEEDED(buffer->QueryInterface(IID_IMF2DBuffer, flat.any()))) flat->GetContiguousLength(&length);
        buffer->SetCurrentLength(length);
        check(MFCreateSample(sample.out()), "sample");
        sample->AddBuffer(buffer.get());
        // Every picture is the next one for the encoder, however long nothing moved.
        sample->SetSampleTime(at);
        sample->SetSampleDuration(SECOND / rate);
        {
            std::lock_guard<std::mutex> hold(times);
            recorded.emplace_back(at, when);
        }
        at += SECOND / rate;
        if (whole.exchange(false)) set(CODECAPI_AVEncVideoForceKeyFrame, 1);
        wants--;
        check(encoder->ProcessInput(0, sample.get(), 0), "giving a picture");
        return true;
    }
};

/** A small picture for people who are not watching. */
class Small {
    static const long long EVERY = 4 * SECOND;
    Converter converter;
    Ref<ID3D11Texture2D> card, memory;
    long long last = 0;
    bool copied = false;
public:
    Small(int w, int h) : converter(w, h, 1), card(texture(w, h, DXGI_FORMAT_NV12, D3D11_BIND_RENDER_TARGET)),
            memory(texture(w, h, DXGI_FORMAT_NV12, 0, D3D11_USAGE_STAGING, D3D11_CPU_ACCESS_READ)) {}

    void add(ID3D11Texture2D *from, int cw, int ch) {
        long long t = now();
        if (!copied && (last == 0 || t - last > EVERY)) {
            last = t;
            converter.convert(from, cw, ch, card.get());
            context->CopyResource(memory.get(), card.get());
            copied = true;
        }
    }

    /** Never waits for the graphics card. */
    void give() {
        D3D11_MAPPED_SUBRESOURCE m;
        if (!copied || now() - last < SECOND / 20 || FAILED(context->Map(memory.get(), 0, D3D11_MAP_READ, D3D11_MAP_FLAG_DO_NOT_WAIT, &m))) return;
        size_t w = static_cast<size_t>(converter.w), h = static_cast<size_t>(converter.h), n = w * h;
        std::vector<BYTE> p(n * 3 / 2);
        const BYTE *from = static_cast<const BYTE *>(m.pData);
        for (size_t y = 0; y < h; y++) memcpy(&p[y * w], from + y * m.RowPitch, w);
        for (size_t y = 0; y < h / 2; y++) {
            const BYTE *row = from + (h + y) * m.RowPitch;
            for (size_t x = 0; x < w / 2; x++) {
                p[n + y * w / 2 + x] = row[2 * x];
                p[n + n / 4 + y * w / 2 + x] = row[2 * x + 1];
            }
        }
        context->Unmap(memory.get(), 0);
        copied = false;
        piece('P', last, nullptr, 0, p.data(), p.size());
    }
};

// ---- where the pictures come from

struct Picture {
    Ref<ID3D11Texture2D> texture;
    int w = 0, h = 0;
    long long recorded = 0;
    Ref<gc::IDirect3D11CaptureFrame> owner; // it is only valid as long as this is
};

typedef ABI::Windows::Foundation::ITypedEventHandler<gc::Direct3D11CaptureFramePool *, IInspectable *> Arrived;
struct Arrival : Arrived {
    HANDLE event = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID id, void **out) override {
        if (IsEqualIID(id, IID_IUnknown) || IsEqualIID(id, IID_IAgileObject) || IsEqualIID(id, __uuidof(Arrived))) {
            *out = this;
            return S_OK;
        }
        *out = nullptr;
        return E_NOINTERFACE;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return 2; }
    ULONG STDMETHODCALLTYPE Release() override { return 1; }
    HRESULT STDMETHODCALLTYPE Invoke(gc::IDirect3D11CaptureFramePool *, IInspectable *) override {
        SetEvent(event);
        return S_OK;
    }
};

template <class T> static Ref<T> factory(const wchar_t *name) {
    HSTRING s;
    check(WindowsCreateString(name, static_cast<UINT32>(wcslen(name)), &s), "name");
    Ref<T> f;
    HRESULT r = RoGetActivationFactory(s, __uuidof(T), f.any());
    WindowsDeleteString(s);
    check(r, "this Windows cannot record like this");
    return f;
}

class Recording {
    Arrival arrival;
    Ref<gc::IGraphicsCaptureItem> item;
    Ref<gc::IDirect3D11CaptureFramePool> pool;
    Ref<gc::IGraphicsCaptureSession> session;
    Ref<d3d::IDirect3DDevice> wrapped;
    ABI::Windows::Graphics::SizeInt32 size = {};
    HWND window = nullptr;
public:
    Recording(bool screen, HANDLE what) {
        window = screen ? nullptr : static_cast<HWND>(what);
        auto interop = factory<IGraphicsCaptureItemInterop>(L"Windows.Graphics.Capture.GraphicsCaptureItem");
        check(screen ? interop->CreateForMonitor(static_cast<HMONITOR>(what), __uuidof(gc::IGraphicsCaptureItem), item.any())
                     : interop->CreateForWindow(window, __uuidof(gc::IGraphicsCaptureItem), item.any()), "this cannot be recorded");
        check(item->get_Size(&size), "size");
        Ref<IDXGIDevice> dxgi;
        Ref<IInspectable> any;
        check(device->QueryInterface(IID_IDXGIDevice, dxgi.any()), "device");
        check(CreateDirect3D11DeviceFromDXGIDevice(dxgi.get(), any.out()), "device");
        check(any->QueryInterface(__uuidof(d3d::IDirect3DDevice), wrapped.any()), "device");
        auto pools = factory<gc::IDirect3D11CaptureFramePoolStatics2>(L"Windows.Graphics.Capture.Direct3D11CaptureFramePool");
        check(pools->CreateFreeThreaded(wrapped.get(), DirectXPixelFormat_B8G8R8A8UIntNormalized, 3, size, pool.out()), "pool");
        EventRegistrationToken token;
        check(pool->add_FrameArrived(&arrival, &token), "arrival");
        check(pool->CreateCaptureSession(item.get(), session.out()), "session");
        Ref<gc::IGraphicsCaptureSession3> border;
        if (SUCCEEDED(session->QueryInterface(__uuidof(gc::IGraphicsCaptureSession3), border.any()))) border->put_IsBorderRequired(FALSE);
        check(session->StartCapture(), "recording");
    }

    HANDLE event() const { return arrival.event; }

    bool gone() const { return window && !IsWindow(window); }

    /** The newest one, if there is any. */
    bool take(Picture &to) {
        bool any = false;
        while (true) {
            Ref<gc::IDirect3D11CaptureFrame> frame;
            if (FAILED(pool->TryGetNextFrame(frame.out())) || !frame) return any;
            Ref<d3d::IDirect3DSurface> surface;
            Ref<DxgiAccess> access;
            ABI::Windows::Graphics::SizeInt32 content;
            ABI::Windows::Foundation::TimeSpan time;
            check(frame->get_Surface(surface.out()), "surface");
            check(surface->QueryInterface(IID_DxgiAccess, access.any()), "surface");
            Picture p;
            check(access->GetInterface(IID_ID3D11Texture2D, p.texture.any()), "surface");
            frame->get_ContentSize(&content);
            frame->get_SystemRelativeTime(&time);
            p.w = content.Width;
            p.h = content.Height;
            p.recorded = time.Duration;
            p.owner = frame;
            close(to);
            to = p;
            any = true;
            if ((content.Width != size.Width || content.Height != size.Height) && content.Width > 0 && content.Height > 0) {
                size = content; // the next ones have the new size
                pool->Recreate(wrapped.get(), DirectXPixelFormat_B8G8R8A8UIntNormalized, 3, size);
            }
        }
    }

    static void close(Picture &p) {
        if (p.owner) { // gives the texture back
            Ref<ABI::Windows::Foundation::IClosable> c;
            if (SUCCEEDED(p.owner->QueryInterface(__uuidof(ABI::Windows::Foundation::IClosable), c.any()))) c->Close();
        }
        p = Picture();
    }
};

/** Something that moves over a quiet background, to find out what a graphics card can do. */
static const int TEST_W = 1280, TEST_H = 720, TEST_PICTURES = 60;
static void paint(ID3D11Texture2D *to, int number) {
    std::vector<UINT32> p(static_cast<size_t>(TEST_W * TEST_H));
    for (int y = 0; y < TEST_H; y++) {
        for (int x = 0; x < TEST_W; x++) {
            bool moving = x > 200 && x < 700 && y > 100 && y < 400;
            UINT32 v = static_cast<UINT32>(moving ? (x + 7 * number) * (y >> 4) : (x >> 3) + (y >> 3)) & 255;
            p[static_cast<size_t>(y * TEST_W + x)] = v | v << 8 | (v / 2) << 16;
        }
    }
    context->UpdateSubresource(to, 0, nullptr, p.data(), TEST_W * 4, 0);
}

static int run(int argc, char **argv) {
    check(RoInitialize(RO_INIT_MULTITHREADED), "COM");
    check(MFStartup(MF_VERSION, MFSTARTUP_LITE), "Media Foundation");
    UINT flags = D3D11_CREATE_DEVICE_BGRA_SUPPORT | D3D11_CREATE_DEVICE_VIDEO_SUPPORT;
    check(D3D11CreateDevice(nullptr, D3D_DRIVER_TYPE_HARDWARE, nullptr, flags, nullptr, 0, D3D11_SDK_VERSION, device.out(), nullptr, context.out()), "graphics card");
    Ref<ID3D10Multithread> threads;
    check(context->QueryInterface(IID_ID3D10Multithread, threads.any()), "threads");
    threads->SetMultithreadProtected(TRUE);
    check(device->QueryInterface(IID_ID3D11VideoDevice, video.any()), "video");
    check(context->QueryInterface(IID_ID3D11VideoContext, videoContext.any()), "video");
    UINT token;
    Ref<IMFDXGIDeviceManager> manager;
    check(MFCreateDXGIDeviceManager(&token, manager.out()), "manager");
    check(manager->ResetDevice(device.get(), token), "manager");

    bool test = strcmp(argv[1], "test") == 0;
    Codec codec = strcmp(argv[3], "h264") == 0 ? Codec{MFVideoFormat_H264, 4} : strcmp(argv[3], "h265") == 0 ? Codec{MFVideoFormat_HEVC, 5} : Codec{MFVideoFormat_AV1, 0};
    std::vector<std::unique_ptr<Layer>> layers;
    for (int i = 6; i + 3 < argc; i += 4) {
        layers.push_back(std::make_unique<Layer>(static_cast<char>('0' + layers.size()), atoi(argv[i]), atoi(argv[i + 1]), atoi(argv[i + 2]), max(1, min(120, atoi(argv[i + 3]))), codec, manager.get()));
    }
    std::unique_ptr<Small> small;
    if (atoi(argv[4]) > 0) small = std::make_unique<Small>(atoi(argv[4]), atoi(argv[5]));
    std::thread([&layers] {
        for (int c; (c = getchar()) != EOF;) {
            size_t i = static_cast<size_t>(c - '0');
            if (i < layers.size()) layers[i]->whole = true;
        }
        quit(0);
    }).detach();
    for (auto &l : layers) std::thread([&l] { l->run(); }).detach();

    timeBeginPeriod(1);
    if (test) {
        auto t = texture(TEST_W, TEST_H, DXGI_FORMAT_B8G8R8A8_UNORM, D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE);
        for (int i = 0; i < TEST_PICTURES; i++) {
            paint(t.get(), i);
            for (auto &l : layers) {
                for (int wait = 0; !l->add(t.get(), TEST_W, TEST_H, now()); wait++) {
                    if (wait > 2000) throw Failed{"it takes no pictures", E_ABORT};
                    Sleep(1);
                }
            }
        }
        while (true) Sleep(1000); // it must give them without knowing that the video ends
    }
    HANDLE what = reinterpret_cast<HANDLE>(static_cast<uintptr_t>(strtoull(argv[2], nullptr, 10)));
    Recording recording(strcmp(argv[1], "screen") == 0, what);
    const long long SHARPEN = SECOND * 6 / 5;
    long long changed = now();
    Picture picture;
    Comparer comparer;
    while (!recording.gone()) {
        long long t = now(), until = t + SECOND / 4;
        for (auto &l : layers) {
            if (!l->has) until = min(until, max(l->due, t + SECOND / 1000)); // later than due: the encoder was busy
            else if (t - changed < SHARPEN) until = min(until, l->given + l->again());
        }
        WaitForSingleObject(recording.event(), static_cast<DWORD>(max(0LL, until - t) / 10000));
        if (recording.take(picture)) {
            // While something moves nothing waits for the answer. When nothing did, only something new is sent.
            bool moving = now() - changed < SHARPEN;
            comparer.ask(picture.texture.get());
            if (!moving && comparer.answer(true) == Comparer::OTHER) {
                changed = now();
                moving = true;
            }
            if (moving) {
                for (auto &l : layers) l->has = false;
                if (small) small->add(picture.texture.get(), picture.w, picture.h);
            }
        }
        if (comparer.answer(false) == Comparer::OTHER) changed = now();
        if (small) small->give();
        t = now();
        for (auto &l : layers) {
            if (!l->has) {
                if (t >= l->due - SECOND / 500 && l->add(picture.texture.get(), picture.w, picture.h, picture.recorded)) {
                    l->has = true;
                    l->due = max(l->due + l->period(), t - l->period() / 2); // one that came late does not delay the next ones
                    l->given = t;
                }
            } else if (t - l->given >= l->again()) {
                // Nothing moves: the last picture gets sharp for one more second, then nothing is sent.
                if (t - changed < SHARPEN || l->whole) l->add(nullptr, 0, 0, t);
                l->given = t;
            }
        }
    }
    return 0;
}

int main(int argc, char **argv) {
    _setmode(_fileno(stdout), _O_BINARY);
    _setmode(_fileno(stdin), _O_BINARY);
    SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    QueryPerformanceFrequency(&frequency);
    if (argc < 10 || argc > 18 || (argc - 6) % 4 != 0) {
        fprintf(stderr, "screencast screen|window|test <handle> h264|h265|av1 <preview width> <preview height> {<width> <height> <kbit/s> <pictures a second>}\n");
        return 2;
    }
    int result = 1;
    try {
        result = run(argc, argv);
    } catch (const Failed &f) {
        fprintf(stderr, "%s failed: 0x%08lx\n", f.what, static_cast<unsigned long>(f.code));
    }
    quit(result);
}
