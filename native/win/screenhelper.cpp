// Helper of the module Video, a program of its own so that nothing in it can harm TeamSpeak.
//   screenhelper list                               screens and windows with small pictures
//   screenhelper sound exclude|include <process id>  what the computer plays: 48 kHz, stereo, 16 bit
//   screenhelper overlay screen|window <handle>     a picture over it that clicks go through and that is not recorded
#include <windows.h>
#include <dwmapi.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <fcntl.h>
#include <io.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

// Not in MinGW's headers yet.
struct LoopbackParams { DWORD target; int mode; };
struct ActivationParams { int type; LoopbackParams loopback; };

static const IID IID_Handler = {0x41D949AB, 0x9862, 0x444A, {0x80, 0xF6, 0xC2, 0x61, 0x33, 0x4D, 0xA5, 0xEB}};
static const IID IID_Agile = {0x94EA2B94, 0xE9CC, 0x49E0, {0xC0, 0xFF, 0xEE, 0x64, 0xCA, 0x8F, 0x5B, 0x90}};
static const IID IID_Client = {0x1CB9AD4C, 0xDBFA, 0x4C32, {0xB1, 0x78, 0xC2, 0xF5, 0x68, 0xA7, 0x03, 0xB2}};
static const IID IID_Capture = {0xC8ADBD64, 0xE71E, 0x48A0, {0xA4, 0xDE, 0x18, 0x5C, 0x39, 0x5C, 0xD3, 0x17}};

struct Operation : IUnknown {
    virtual HRESULT STDMETHODCALLTYPE GetActivateResult(HRESULT *result, IUnknown **object) = 0;
};
struct Handler : IUnknown {
    HANDLE done = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID id, void **out) override {
        if (IsEqualIID(id, IID_IUnknown) || IsEqualIID(id, IID_Handler) || IsEqualIID(id, IID_Agile)) {
            *out = this;
            return S_OK;
        }
        *out = nullptr;
        return E_NOINTERFACE;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return 2; }
    ULONG STDMETHODCALLTYPE Release() override { return 1; }
    virtual HRESULT STDMETHODCALLTYPE ActivateCompleted(Operation *) {
        SetEvent(done);
        return S_OK;
    }
};
typedef HRESULT(STDAPICALLTYPE *Activate)(LPCWSTR, REFIID, PROPVARIANT *, Handler *, Operation **);

static int fail(const char *what, HRESULT code) {
    fprintf(stderr, "%s failed: 0x%08lx\n", what, static_cast<unsigned long>(code));
    return 1;
}

static int sound(bool include, DWORD process) {
    HRESULT r = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    if (FAILED(r)) return fail("COM", r);
    auto activate = reinterpret_cast<Activate>(reinterpret_cast<void *>(GetProcAddress(LoadLibraryW(L"mmdevapi.dll"), "ActivateAudioInterfaceAsync")));
    if (!activate) return fail("ActivateAudioInterfaceAsync", E_NOTIMPL);
    ActivationParams params = {1, {process, include ? 0 : 1}};
    PROPVARIANT value;
    PropVariantInit(&value);
    value.vt = VT_BLOB;
    value.blob.cbSize = sizeof(params);
    value.blob.pBlobData = reinterpret_cast<BYTE *>(&params);
    static Handler handler;
    Operation *operation = nullptr;
    r = activate(L"VAD\\Process_Loopback", IID_Client, &value, &handler, &operation);
    if (FAILED(r)) return fail("activation", r);
    if (WaitForSingleObject(handler.done, 5000) != WAIT_OBJECT_0) return fail("activation", E_ABORT);
    HRESULT result = E_FAIL;
    IUnknown *object = nullptr;
    r = operation->GetActivateResult(&result, &object);
    if (FAILED(r) || FAILED(result)) return fail("activation", FAILED(r) ? r : result);
    IAudioClient *client = nullptr;
    r = object->QueryInterface(IID_Client, reinterpret_cast<void **>(&client));
    if (FAILED(r)) return fail("client", r);
    WAVEFORMATEX format = {WAVE_FORMAT_PCM, 2, 48000, 48000 * 4, 4, 16, 0};
    r = client->Initialize(AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_EVENTCALLBACK
            | 0x80000000 /* convert */ | 0x08000000, 200000, 0, &format, nullptr);
    if (FAILED(r)) return fail("initialize", r);
    HANDLE ready = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    client->SetEventHandle(ready);
    IAudioCaptureClient *capture = nullptr;
    r = client->GetService(IID_Capture, reinterpret_cast<void **>(&capture));
    if (FAILED(r)) return fail("capture", r);
    r = client->Start();
    if (FAILED(r)) return fail("start", r);
    // While nothing plays nothing arrives: fill up with silence, so that the time stays right.
    LARGE_INTEGER frequency, begin, now;
    QueryPerformanceFrequency(&frequency);
    QueryPerformanceCounter(&begin);
    long long written = 0;
    std::vector<short> silence(4800 * 2, 0);
    while (true) {
        WaitForSingleObject(ready, 20);
        UINT32 size = 0;
        while (SUCCEEDED(r = capture->GetNextPacketSize(&size)) && size > 0) {
            BYTE *data;
            UINT32 frames;
            DWORD flags;
            r = capture->GetBuffer(&data, &frames, &flags, nullptr, nullptr);
            if (FAILED(r)) return fail("read", r);
            if (flags & AUDCLNT_BUFFERFLAGS_SILENT) {
                for (UINT32 rest = frames; rest > 0;) {
                    UINT32 n = rest < 4800 ? rest : 4800;
                    fwrite(silence.data(), 4, n, stdout);
                    rest -= n;
                }
            } else {
                fwrite(data, 4, frames, stdout);
            }
            written += frames;
            capture->ReleaseBuffer(frames);
        }
        if (FAILED(r)) return fail("read", r);
        QueryPerformanceCounter(&now);
        long long due = (now.QuadPart - begin.QuadPart) * 48000 / frequency.QuadPart;
        while (due - written > 4800) { // 100 ms behind
            fwrite(silence.data(), 4, 2400, stdout);
            written += 2400;
        }
        if (fflush(stdout) != 0 || ferror(stdout)) return 0; // nobody listens any more
    }
}

// ---- list

static const int WIDTH = 240;
static const int HEIGHT = 135;

/** One line of text, then the picture: WIDTH x HEIGHT, 4 bytes for each point (blue, green, red, unused). */
static void item(const char *kind, unsigned long long handle, DWORD process, int w, int h, const std::wstring &title, HDC from, int x, int y) {
    std::string name(title.size() * 3 + 1, '\0');
    name.resize(static_cast<size_t>(WideCharToMultiByte(CP_UTF8, 0, title.data(), static_cast<int>(title.size()), &name[0], static_cast<int>(name.size()), nullptr, nullptr)));
    for (char &c : name) {
        if (static_cast<unsigned char>(c) < ' ') c = ' ';
    }
    BITMAPINFO info = {};
    info.bmiHeader.biSize = sizeof(info.bmiHeader);
    info.bmiHeader.biWidth = WIDTH;
    info.bmiHeader.biHeight = -HEIGHT;
    info.bmiHeader.biPlanes = 1;
    info.bmiHeader.biBitCount = 32;
    void *bits = nullptr;
    HDC small = CreateCompatibleDC(nullptr);
    HBITMAP bitmap = CreateDIBSection(small, &info, DIB_RGB_COLORS, &bits, nullptr, 0);
    if (!bitmap) {
        DeleteDC(small);
        return;
    }
    HGDIOBJ old = SelectObject(small, bitmap);
    double scale = static_cast<double>(WIDTH) / w < static_cast<double>(HEIGHT) / h ? static_cast<double>(WIDTH) / w : static_cast<double>(HEIGHT) / h;
    int tw = static_cast<int>(w * scale), th = static_cast<int>(h * scale);
    SetStretchBltMode(small, HALFTONE);
    StretchBlt(small, (WIDTH - tw) / 2, (HEIGHT - th) / 2, tw, th, from, x, y, w, h, SRCCOPY);
    GdiFlush();
    printf("%s\t%llu\t%lu\t%d\t%d\t%s\n", kind, handle, static_cast<unsigned long>(process), w, h, name.c_str());
    fwrite(bits, 4, WIDTH * HEIGHT, stdout);
    SelectObject(small, old);
    DeleteObject(bitmap);
    DeleteDC(small);
}

static BOOL CALLBACK monitor(HMONITOR m, HDC, LPRECT r, LPARAM count) {
    HDC screen = GetDC(nullptr);
    int n = ++*reinterpret_cast<int *>(count);
    item("screen", reinterpret_cast<unsigned long long>(m), 0, r->right - r->left, r->bottom - r->top, L"Screen " + std::to_wstring(n), screen, r->left, r->top);
    ReleaseDC(nullptr, screen);
    return TRUE;
}

static BOOL CALLBACK window(HWND w, LPARAM) {
    wchar_t title[256];
    RECT r;
    DWORD cloaked = 0;
    if (!IsWindowVisible(w) || IsIconic(w) || GetWindow(w, GW_OWNER) || (GetWindowLongPtrW(w, GWL_EXSTYLE) & WS_EX_TOOLWINDOW) || IsHungAppWindow(w)
            || GetWindowTextW(w, title, 256) == 0 || !GetWindowRect(w, &r) || r.right - r.left < 120 || r.bottom - r.top < 80
            || (SUCCEEDED(DwmGetWindowAttribute(w, DWMWA_CLOAKED, &cloaked, sizeof(cloaked))) && cloaked)) {
        return TRUE;
    }
    DWORD process = 0;
    GetWindowThreadProcessId(w, &process);
    int width = r.right - r.left, height = r.bottom - r.top;
    HDC screen = GetDC(nullptr);
    HDC memory = CreateCompatibleDC(screen);
    HBITMAP bitmap = CreateCompatibleBitmap(screen, width, height);
    HGDIOBJ old = SelectObject(memory, bitmap);
    PrintWindow(w, memory, 2 /* also what the graphics card draws */);
    item("window", reinterpret_cast<unsigned long long>(w), process, width, height, title, memory, 0, 0);
    SelectObject(memory, old);
    DeleteObject(bitmap);
    DeleteDC(memory);
    ReleaseDC(nullptr, screen);
    return TRUE;
}

// ---- overlay

static CRITICAL_SECTION guard;
static std::vector<BYTE> points;
static int place[4]; // left, top, width, height within the target; no width: nothing to show
static bool fresh = false;

/** Reads pictures: four numbers, then blue, green, red and opacity of each point. */
static DWORD WINAPI pictures(LPVOID) {
    int next[4];
    std::vector<BYTE> data;
    while (fread(next, 4, 4, stdin) == 4) {
        if (next[2] < 0 || next[3] < 0 || next[2] > 16384 || next[3] > 16384) break;
        data.resize(static_cast<size_t>(next[2]) * static_cast<size_t>(next[3]) * 4);
        if (!data.empty() && fread(data.data(), 1, data.size(), stdin) != data.size()) break;
        EnterCriticalSection(&guard);
        points.swap(data);
        memcpy(place, next, sizeof(place));
        fresh = true;
        LeaveCriticalSection(&guard);
    }
    ExitProcess(0);
}

static bool target(bool screen, HANDLE handle, RECT *r) {
    if (screen) {
        MONITORINFO info = {};
        info.cbSize = sizeof(info);
        if (!GetMonitorInfoW(static_cast<HMONITOR>(handle), &info)) return false;
        *r = info.rcMonitor;
        return true;
    }
    HWND w = static_cast<HWND>(handle);
    return SUCCEEDED(DwmGetWindowAttribute(w, DWMWA_EXTENDED_FRAME_BOUNDS, r, sizeof(*r))) || GetWindowRect(w, r);
}

static int overlay(bool screen, HANDLE handle) {
    WNDCLASSW c = {};
    c.lpfnWndProc = DefWindowProcW;
    c.hInstance = GetModuleHandleW(nullptr);
    c.lpszClassName = L"ts3jbridge-overlay";
    RegisterClassW(&c);
    HWND w = CreateWindowExW(WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW | (screen ? WS_EX_TOPMOST : 0), c.lpszClassName, L"", WS_POPUP,
            0, 0, 1, 1, nullptr, nullptr, c.hInstance, nullptr);
    if (!w) return fail("window", static_cast<HRESULT>(GetLastError()));
    // Windows only keeps a window out of recordings if it is drawn like this, not with UpdateLayeredWindow.
    SetLayeredWindowAttributes(w, 0, 255, LWA_ALPHA);
    DWM_BLURBEHIND clear = {};
    clear.dwFlags = DWM_BB_ENABLE | DWM_BB_BLURREGION;
    clear.fEnable = TRUE;
    clear.hRgnBlur = CreateRectRgn(0, 0, -1, -1); // nothing: what is not drawn is transparent
    DwmEnableBlurBehindWindow(w, &clear);
    DeleteObject(clear.hRgnBlur);
    // Before Windows 10 2004 it would be in the video as well, and everybody would see the pointers twice.
    if (screen && !SetWindowDisplayAffinity(w, 0x11 /* not recorded */)) return fail("affinity", static_cast<HRESULT>(GetLastError()));
    InitializeCriticalSection(&guard);
    CreateThread(nullptr, 0, pictures, nullptr, 0, nullptr);
    RECT r = {}, before = {}, drawn = {};
    bool shown = false;
    std::vector<BYTE> now;
    int at[4] = {};
    while (screen || IsWindow(static_cast<HWND>(handle))) {
        MSG m;
        while (PeekMessageW(&m, nullptr, 0, 0, PM_REMOVE)) DispatchMessageW(&m);
        bool there = target(screen, handle, &r) && (screen || (!IsIconic(static_cast<HWND>(handle)) && IsWindowVisible(static_cast<HWND>(handle))));
        int width = r.right - r.left, height = r.bottom - r.top;
        if (there && (width != before.right - before.left || height != before.bottom - before.top)) {
            printf("%d %d\n", width, height);
            if (fflush(stdout) != 0) return 0;
        }
        bool moved = there && memcmp(&r, &before, sizeof(r)) != 0;
        if (there) before = r;
        EnterCriticalSection(&guard);
        bool other = fresh;
        if (fresh) {
            now.swap(points);
            memcpy(at, place, sizeof(at));
            fresh = false;
        }
        LeaveCriticalSection(&guard);
        bool show = there && at[2] > 0 && at[3] > 0;
        if (show && (moved || !shown)) {
            SetWindowPos(w, nullptr, r.left, r.top, width, height, SWP_NOZORDER | SWP_NOACTIVATE | SWP_NOOWNERZORDER);
        }
        if (show != shown) {
            ShowWindow(w, show ? SW_SHOWNOACTIVATE : SW_HIDE);
        }
        if (show && (other || moved || !shown)) {
            // In one step, so that nothing flickers: what was there before, and the new part.
            RECT part = {at[0], at[1], at[0] + at[2], at[1] + at[3]}, all = {0, 0, width, height}, both;
            UnionRect(&both, &part, &drawn);
            if (moved || !shown) both = all;
            IntersectRect(&both, &both, &all);
            int bw = both.right - both.left, bh = both.bottom - both.top;
            BITMAPINFO info = {};
            info.bmiHeader.biSize = sizeof(info.bmiHeader);
            info.bmiHeader.biWidth = bw;
            info.bmiHeader.biHeight = -bh;
            info.bmiHeader.biPlanes = 1;
            info.bmiHeader.biBitCount = 32;
            void *bits = nullptr;
            HDC to = GetDC(w), memory = CreateCompatibleDC(to);
            HBITMAP bitmap = bw > 0 && bh > 0 ? CreateDIBSection(memory, &info, DIB_RGB_COLORS, &bits, nullptr, 0) : nullptr;
            if (bitmap) {
                for (int y = at[1] > 0 ? at[1] : 0; y < at[1] + at[3] && y < height; y++) {
                    int x = at[0] > 0 ? at[0] : 0, end = at[0] + at[2] < width ? at[0] + at[2] : width;
                    if (end > x) {
                        memcpy(static_cast<BYTE *>(bits) + (static_cast<size_t>(y - both.top) * static_cast<size_t>(bw) + static_cast<size_t>(x - both.left)) * 4,
                                now.data() + (static_cast<size_t>(y - at[1]) * static_cast<size_t>(at[2]) + static_cast<size_t>(x - at[0])) * 4, static_cast<size_t>(end - x) * 4);
                    }
                }
                HGDIOBJ old = SelectObject(memory, bitmap);
                BitBlt(to, both.left, both.top, bw, bh, memory, 0, 0, SRCCOPY);
                SelectObject(memory, old);
                DeleteObject(bitmap);
            }
            DeleteDC(memory);
            ReleaseDC(w, to);
            drawn = part;
        }
        if (show) { // right above the window, below what covers it
            HWND over = screen ? HWND_TOPMOST : GetWindow(static_cast<HWND>(handle), GW_HWNDPREV);
            if (over != w && (!shown || !screen)) {
                SetWindowPos(w, over ? over : HWND_TOP, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE | SWP_NOOWNERZORDER);
            }
        }
        shown = show;
        Sleep(show ? 15 : 60);
    }
    return 0;
}

int main(int argc, char **argv) {
    _setmode(_fileno(stdout), _O_BINARY);
    SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    if (argc == 2 && strcmp(argv[1], "list") == 0) {
        int count = 0;
        EnumDisplayMonitors(nullptr, nullptr, monitor, reinterpret_cast<LPARAM>(&count));
        EnumWindows(window, 0);
        return 0;
    }
    if (argc == 4 && strcmp(argv[1], "sound") == 0) {
        return sound(strcmp(argv[2], "include") == 0, static_cast<DWORD>(strtoul(argv[3], nullptr, 10)));
    }
    if (argc == 4 && strcmp(argv[1], "overlay") == 0) {
        _setmode(_fileno(stdin), _O_BINARY);
        return overlay(strcmp(argv[2], "screen") == 0, reinterpret_cast<HANDLE>(static_cast<uintptr_t>(strtoull(argv[3], nullptr, 10))));
    }
    fprintf(stderr, "screenhelper list | overlay screen|window <handle> | sound exclude|include <process id>\n");
    return 2;
}
