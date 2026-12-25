// Helper of the module Video for X11, a program of its own so that nothing in it can harm TeamSpeak.
//   screenhelper list        screens and windows with small pictures
//   screenhelper watch <id>  ends as soon as the window is gone or has another size
//   screenhelper overlay screen <x,y> | window <id> | picked <x,y,width,height>
//                            shows pictures over it that come through the input: x, y, width, height, then the points
//   screenhelper sound exclude|include <process id>  what the computer plays: 48 kHz, stereo, 16 bit
// On Wayland it only sees the windows of X11 programs, and no screens.
#include "sound.h"
#include <X11/Xatom.h>
#include <X11/Xlib.h>
#include <X11/Xutil.h>
#include <dlfcn.h>
#include <poll.h>
#include <unistd.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

static const int WIDTH = 240;
static const int HEIGHT = 135;

static Display *display;
static bool failed;

/** Windows may close at any moment: that is no reason to end. */
static int onError(Display *, XErrorEvent *) {
    failed = true;
    return 0;
}

static std::vector<unsigned long> numbers(Window w, const char *name, Atom type) {
    std::vector<unsigned long> all;
    Atom actual;
    int format;
    unsigned long count, rest;
    unsigned char *data = nullptr;
    if (XGetWindowProperty(display, w, XInternAtom(display, name, False), 0, 4096, False, type, &actual, &format, &count, &rest, &data) == Success && data) {
        if (format == 32) {
            auto *values = reinterpret_cast<unsigned long *>(data);
            all.assign(values, values + count);
        }
        XFree(data);
    }
    return all;
}

static std::string title(Window w) {
    std::string name;
    Atom actual;
    int format;
    unsigned long count, rest;
    unsigned char *data = nullptr;
    if (XGetWindowProperty(display, w, XInternAtom(display, "_NET_WM_NAME", False), 0, 256, False, XInternAtom(display, "UTF8_STRING", False),
                &actual, &format, &count, &rest, &data) == Success && data) {
        if (format == 8) name.assign(reinterpret_cast<char *>(data), count);
        XFree(data);
    }
    XTextProperty old;
    if (name.empty() && XGetWMName(display, w, &old) && old.value) {
        char **list = nullptr;
        int n = 0;
        if (Xutf8TextPropertyToTextList(display, &old, &list, &n) >= Success && list) {
            if (n > 0 && list[0]) name = list[0];
            XFreeStringList(list);
        }
        XFree(old.value);
    }
    for (char &c : name) {
        if (static_cast<unsigned char>(c) < ' ') c = ' ';
    }
    return name;
}

/** One line of text, then the picture: WIDTH x HEIGHT, 4 bytes for each point (blue, green, red, unused). */
static void item(const char *kind, const std::string &id, unsigned long process, int w, int h, const std::string &name, Window from, int x, int y,
        int partX, int partY, int partW, int partH) {
    std::vector<unsigned char> small(WIDTH * HEIGHT * 4, 0);
    failed = false;
    XImage *image = partW > 0 && partH > 0 ? XGetImage(display, from, x + partX, y + partY, static_cast<unsigned>(partW), static_cast<unsigned>(partH), AllPlanes, ZPixmap) : nullptr;
    if (image && image->bits_per_pixel == 32 && image->byte_order == LSBFirst) {
        double scale = static_cast<double>(WIDTH) / w < static_cast<double>(HEIGHT) / h ? static_cast<double>(WIDTH) / w : static_cast<double>(HEIGHT) / h;
        int tw = static_cast<int>(w * scale), th = static_cast<int>(h * scale), left = (WIDTH - tw) / 2, top = (HEIGHT - th) / 2;
        for (int ty = 0; ty < th; ty++) {
            for (int tx = 0; tx < tw; tx++) {
                int x0 = static_cast<int>(tx / scale), x1 = static_cast<int>((tx + 1) / scale), y0 = static_cast<int>(ty / scale), y1 = static_cast<int>((ty + 1) / scale);
                unsigned long sum[3] = {0, 0, 0}, n = 0;
                for (int py = y0; py < y1 || py == y0; py++) {
                    for (int px = x0; px < x1 || px == x0; px++) {
                        int ix = px - partX, iy = py - partY;
                        if (ix < 0 || iy < 0 || ix >= partW || iy >= partH) continue;
                        const unsigned char *p = reinterpret_cast<unsigned char *>(image->data) + iy * image->bytes_per_line + ix * 4;
                        for (int c = 0; c < 3; c++) sum[c] += p[c];
                        n++;
                    }
                }
                unsigned char *to = &small[static_cast<size_t>(((top + ty) * WIDTH + left + tx) * 4)];
                for (int c = 0; n > 0 && c < 3; c++) to[c] = static_cast<unsigned char>(sum[c] / n);
            }
        }
    }
    if (image) XDestroyImage(image);
    printf("%s\t%s\t%lu\t%d\t%d\t%s\n", kind, id.c_str(), process, w, h, name.c_str());
    fwrite(small.data(), 1, small.size(), stdout);
}

// As in X11/extensions/Xrandr.h; loaded at run time, so that the helper also starts without it.
struct Monitor { Atom name; Bool primary, automatic; int outputs, x, y, width, height, widthMm, heightMm; unsigned long *list; };

static std::vector<Monitor> monitors(Window root) {
    int count = 0;
    Monitor *all = nullptr;
    void *library = dlopen("libXrandr.so.2", RTLD_NOW);
    if (library) {
        auto version = reinterpret_cast<int (*)(Display *, int *, int *)>(dlsym(library, "XRRQueryVersion"));
        auto monitors = reinterpret_cast<Monitor *(*)(Display *, Window, Bool, int *)>(dlsym(library, "XRRGetMonitors"));
        int major = 0, minor = 0;
        if (version && monitors && version(display, &major, &minor) && (major > 1 || minor >= 5)) all = monitors(display, root, True, &count);
    }
    Monitor whole = {};
    whole.width = DisplayWidth(display, DefaultScreen(display));
    whole.height = DisplayHeight(display, DefaultScreen(display));
    if (!all || count < 1) {
        all = &whole;
        count = 1;
    }
    return std::vector<Monitor>(all, all + count);
}

static void screens(Window root) {
    std::vector<Monitor> all = monitors(root);
    for (size_t i = 0; i < all.size(); i++) {
        item("screen", std::to_string(all[i].x) + "," + std::to_string(all[i].y), 0, all[i].width, all[i].height, "Screen " + std::to_string(i + 1),
                root, all[i].x, all[i].y, 0, 0, all[i].width, all[i].height);
    }
}

static bool has(const std::vector<unsigned long> &values, const char *name) {
    Atom wanted = XInternAtom(display, name, False);
    for (unsigned long v : values) {
        if (v == wanted) return true;
    }
    return false;
}

static void window(Window w, Window root) {
    failed = false;
    XWindowAttributes a;
    if (!XGetWindowAttributes(display, w, &a) || failed || a.map_state != IsViewable || a.c_class != InputOutput || a.override_redirect || a.width < 120 || a.height < 80) return;
    auto state = numbers(w, "_NET_WM_STATE", XA_ATOM), type = numbers(w, "_NET_WM_WINDOW_TYPE", XA_ATOM);
    if (has(state, "_NET_WM_STATE_HIDDEN") || has(type, "_NET_WM_WINDOW_TYPE_DOCK") || has(type, "_NET_WM_WINDOW_TYPE_DESKTOP")) return;
    std::string name = title(w);
    int x = 0, y = 0;
    Window child;
    if (name.empty() || !XTranslateCoordinates(display, w, root, 0, 0, &x, &y, &child) || failed) return;
    auto process = numbers(w, "_NET_WM_PID", XA_CARDINAL);
    // only what is on the screen can be read
    int left = x < 0 ? -x : 0, top = y < 0 ? -y : 0;
    int right = a.width < DisplayWidth(display, DefaultScreen(display)) - x ? a.width : DisplayWidth(display, DefaultScreen(display)) - x;
    int bottom = a.height < DisplayHeight(display, DefaultScreen(display)) - y ? a.height : DisplayHeight(display, DefaultScreen(display)) - y;
    item("window", std::to_string(w), process.empty() ? 0 : process[0], a.width, a.height, name, w, 0, 0, left, top, right - left, bottom - top);
}

/** The program's window inside the frame of the window manager. */
static Window client(Window w, int depth) {
    Atom state = XInternAtom(display, "WM_STATE", False);
    if (!numbers(w, "WM_STATE", state).empty() || depth > 3) return w;
    Window r, parent, *children = nullptr, found = w;
    unsigned count = 0;
    if (XQueryTree(display, w, &r, &parent, &children, &count) && children) {
        for (unsigned i = 0; i < count && found == w; i++) {
            Window c = client(children[i], depth + 1);
            if (!numbers(c, "WM_STATE", state).empty()) found = c;
        }
        XFree(children);
    }
    return found;
}

static int list() {
    Window root = DefaultRootWindow(display);
    if (!getenv("WAYLAND_DISPLAY")) screens(root); // it would only be black there
    std::vector<unsigned long> all = numbers(root, "_NET_CLIENT_LIST", XA_WINDOW);
    if (all.empty()) { // the window manager does not tell
        Window r, parent, *children = nullptr;
        unsigned count = 0;
        if (XQueryTree(display, root, &r, &parent, &children, &count) && children) {
            for (unsigned i = 0; i < count; i++) {
                all.push_back(client(children[i], 0));
            }
            XFree(children);
        }
    }
    for (unsigned long w : all) window(w, root);
    return 0;
}

static int watch(Window w) {
    XWindowAttributes a;
    XSelectInput(display, w, StructureNotifyMask);
    if (!XGetWindowAttributes(display, w, &a) || failed) return 0;
    while (true) {
        XEvent e;
        XNextEvent(display, &e);
        if (e.type == DestroyNotify || e.type == UnmapNotify) return 0;
        if (e.type != ConfigureNotify || (e.xconfigure.width == a.width && e.xconfigure.height == a.height)) continue;
        // still being dragged: wait until the size stays
        for (int quiet = 0; quiet < 4; quiet++) {
            usleep(100000);
            while (XCheckTypedEvent(display, ConfigureNotify, &e)) quiet = -1;
        }
        return 0;
    }
}

// ---- pictures over what is shared

struct Area { int x, y, width, height; };

/**
 * A picked screen of a Wayland desktop. It counts in other points than X11 if the desktop enlarges everything, so the
 * place has to fit after enlarging.
 */
static bool picked(const char *text, Window root, Area *to) {
    std::vector<Monitor> all = monitors(root);
    int x, y, w, h;
    bool told = sscanf(text, "%d,%d,%d,%d", &x, &y, &w, &h) == 4 && w > 0 && h > 0;
    if (strcmp(text, "window") == 0) return false; // no program is told where it is
    const Monitor *found = all.size() == 1 ? &all[0] : nullptr;
    for (size_t i = 0; told && !found && i < all.size(); i++) {
        double scale = static_cast<double>(all[i].width) / w;
        if (abs(static_cast<int>(h * scale) - all[i].height) <= 2 && abs(static_cast<int>(x * scale) - all[i].x) <= 2 && abs(static_cast<int>(y * scale) - all[i].y) <= 2) found = &all[i];
    }
    if (!found) return false;
    *to = {found->x, found->y, found->width, found->height};
    return true;
}

static bool place(const char *kind, const char *what, Window root, Area *to) {
    if (strcmp(kind, "picked") == 0) return picked(what, root, to);
    if (strcmp(kind, "screen") == 0) {
        int x, y;
        if (sscanf(what, "%d,%d", &x, &y) != 2) return false;
        for (const Monitor &m : monitors(root)) {
            if (m.x == x && m.y == y) {
                *to = {x, y, m.width, m.height};
                return true;
            }
        }
        return false;
    }
    XWindowAttributes a;
    Window child, w = strtoul(what, nullptr, 10);
    failed = false;
    int x, y;
    if (!XGetWindowAttributes(display, w, &a) || failed || !XTranslateCoordinates(display, w, root, 0, 0, &x, &y, &child) || failed) return false;
    *to = {x, y, a.map_state == IsViewable ? a.width : 0, a.height};
    return true;
}

static bool readAll(void *to, size_t n) {
    auto *at = static_cast<char *>(to);
    while (n > 0) {
        ssize_t r = read(STDIN_FILENO, at, n);
        if (r <= 0) return false;
        at += r;
        n -= static_cast<size_t>(r);
    }
    return true;
}

/** The window is only as large as the pointers: one over the whole screen would make the desktop put everything together all the time. */
static int overlay(const char *kind, const char *what) {
    Window root = DefaultRootWindow(display);
    XVisualInfo visual;
    Area target = {}, before = {};
    if (!XMatchVisualInfo(display, DefaultScreen(display), 32, TrueColor, &visual) || !place(kind, what, root, &target)) return 1;
    // XShapeCombineRectangles(display, window, kind, x, y, rectangles, count, operation, order)
    typedef void (*Shape)(Display *, Window, int, int, int, XRectangle *, int, int, int);
    void *library = dlopen("libXext.so.6", RTLD_NOW);
    auto shape = library ? reinterpret_cast<Shape>(dlsym(library, "XShapeCombineRectangles")) : nullptr;
    if (!shape) return 1; // it would swallow the clicks
    std::string manager = "_NET_WM_CM_S" + std::to_string(DefaultScreen(display));
    bool clear = getenv("WAYLAND_DISPLAY") || XGetSelectionOwner(display, XInternAtom(display, manager.c_str(), False)) != None;
    bool recorded = strcmp(kind, "window") != 0; // the picture of a window is without what lies over it, if something puts them together
    XSetWindowAttributes a = {};
    a.override_redirect = True;
    a.colormap = XCreateColormap(display, root, visual.visual, AllocNone);
    Window w = XCreateWindow(display, root, 0, 0, 1, 1, 0, 32, InputOutput, visual.visual, CWOverrideRedirect | CWColormap | CWBorderPixel | CWBackPixel, &a);
    shape(display, w, 2 /* input */, 0, 0, nullptr, 0, 0 /* set */, 0);
    XStoreName(display, w, "Pointers");
    GC gc = XCreateGC(display, w, 0, nullptr);
    std::vector<unsigned char> points;
    Area part = {};
    bool shown = false;
    while (true) {
        bool there = place(kind, what, root, &target) && target.width > 0;
        if (failed) return 0;
        if (there && (target.width != before.width || target.height != before.height)) {
            printf("%d %d%s\n", target.width, target.height, recorded || !clear ? " recorded" : "");
            if (fflush(stdout) != 0) return 0;
        }
        bool moved = memcmp(&target, &before, sizeof(target)) != 0, other = false;
        if (there) before = target;
        pollfd in = {STDIN_FILENO, POLLIN, 0};
        // a screen stays where it is, a window may be dragged
        int wait = !shown || strcmp(kind, "window") != 0 ? 1000 : 50;
        if (poll(&in, 1, moved ? 0 : wait) > 0) {
            int32_t head[4];
            if (!readAll(head, sizeof(head)) || head[2] < 0 || head[3] < 0 || head[2] > 16384 || head[3] > 16384) return 0;
            part = {head[0], head[1], head[2], head[3]};
            points.resize(static_cast<size_t>(part.width) * static_cast<size_t>(part.height) * 4);
            if (!points.empty() && !readAll(points.data(), points.size())) return 0;
            other = true;
        }
        bool show = there && part.width > 0 && part.height > 0;
        if (show && (other || moved)) {
            auto width = static_cast<unsigned>(part.width), height = static_cast<unsigned>(part.height);
            if (!clear) { // nothing mixes the windows: leave out what is not drawn
                std::vector<XRectangle> drawn;
                for (int y = 0; y < part.height; y++) {
                    for (int x = 0; x < part.width; x++) {
                        int from = x;
                        while (x < part.width && points[(static_cast<size_t>(y) * width + static_cast<size_t>(x)) * 4 + 3] > 127) x++;
                        if (x > from) drawn.push_back({static_cast<short>(from), static_cast<short>(y), static_cast<unsigned short>(x - from), 1});
                    }
                }
                shape(display, w, 0 /* bounding */, 0, 0, drawn.data(), static_cast<int>(drawn.size()), 0, 0);
            }
            // as the background, so that nothing flickers when it moves
            Pixmap picture = XCreatePixmap(display, w, width, height, 32);
            XImage *image = XCreateImage(display, visual.visual, 32, ZPixmap, 0, reinterpret_cast<char *>(points.data()), width, height, 32, 0);
            if (image) {
                image->byte_order = LSBFirst;
                XPutImage(display, picture, gc, image, 0, 0, 0, 0, width, height);
                image->data = nullptr; // it is not Xlib's
                XDestroyImage(image);
            }
            XSetWindowBackgroundPixmap(display, w, picture);
            XMoveResizeWindow(display, w, target.x + part.x, target.y + part.y, width, height);
            if (!shown) XMapRaised(display, w);
            XClearWindow(display, w);
            XFreePixmap(display, picture);
        }
        if (!show && shown) XUnmapWindow(display, w);
        shown = show;
        XSync(display, True);
        failed = false;
    }
}

int main(int argc, char **argv) {
    if (argc == 4 && strcmp(argv[1], "sound") == 0) return sound(strcmp(argv[2], "include") == 0, atol(argv[3]));
    display = XOpenDisplay(nullptr);
    if (!display) {
        fprintf(stderr, "No X11 display\n");
        return 1;
    }
    XSetErrorHandler(onError);
    if (argc == 2 && strcmp(argv[1], "list") == 0) return list();
    if (argc == 4 && strcmp(argv[1], "overlay") == 0) return overlay(argv[2], argv[3]);
    if (argc == 3 && strcmp(argv[1], "watch") == 0) return watch(strtoul(argv[2], nullptr, 10));
    fprintf(stderr, "screenhelper list | watch <window id> | overlay screen|window|picked <place> | sound exclude|include <process id>\n");
    return 2;
}
