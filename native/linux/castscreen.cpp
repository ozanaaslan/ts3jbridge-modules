// Helper of the module Video for Wayland. There a program may only record what the user picks in a window of the
// system: the portal shows it (over D-Bus), PipeWire brings the pictures.
//   castscreen
// Out: one line, "cancelled", "failed <why>" or "ready <width> <height> <screen|window> <socket>" (separated by tabs).
//      Whoever connects to the socket gets the current picture again and again: 4 bytes for each point (blue, green,
//      red, unused). While nothing moves it pauses after a while: then the encoder would throw them away anyway.
//      One connection at a time, any number after each other.
// In:  "rate <pictures per second>". Ends with its input.
#include <dbus/dbus.h>
#include <pipewire/pipewire.h>
#include <spa/param/video/format-utils.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <csignal>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

static const char *PORTAL = "org.freedesktop.portal.Desktop";
static const char *PLACE = "/org/freedesktop/portal/desktop";
static const char *CAST = "org.freedesktop.portal.ScreenCast";

static DBusConnection *bus;
static std::string session, path;
static pw_main_loop *loop;
static pw_stream *stream;
static spa_video_info_raw format;
static std::mutex guard;
static std::condition_variable fresh;
using Picture = std::vector<unsigned char>;
static std::shared_ptr<const Picture> picture; // the newest; never changed once it is here, so it is sent without a copy
static std::shared_ptr<Picture> spare[3]; // one is shown, one is being sent, one is free
static unsigned long number; // of the newest
static int width, height; // of what is sent; stays, whatever happens to a window
static std::atomic<int> rate{30};
static const char *kind = "screen";
static std::string where; // the picked screen on the desktop: x,y,width,height; empty if the desktop does not tell

[[noreturn]] static void leave(const std::string &line) {
    if (!line.empty()) {
        printf("%s\n", line.c_str());
        fflush(stdout);
    }
    if (!path.empty()) unlink(path.c_str());
    _exit(line.empty() ? 0 : 1);
}

[[noreturn]] static void fail(const std::string &why) { leave("failed\t" + why); }

// ---- the portal

static void option(DBusMessageIter *options, const char *name, int type, const char *signature, const void *value) {
    DBusMessageIter entry, variant;
    dbus_message_iter_open_container(options, DBUS_TYPE_DICT_ENTRY, nullptr, &entry);
    dbus_message_iter_append_basic(&entry, DBUS_TYPE_STRING, &name);
    dbus_message_iter_open_container(&entry, DBUS_TYPE_VARIANT, signature, &variant);
    dbus_message_iter_append_basic(&variant, type, value);
    dbus_message_iter_close_container(&entry, &variant);
    dbus_message_iter_close_container(options, &entry);
}

static void text(DBusMessageIter *options, const char *name, const std::string &value) {
    const char *v = value.c_str();
    option(options, name, DBUS_TYPE_STRING, "s", &v);
}

static void count32(DBusMessageIter *options, const char *name, dbus_uint32_t value) { option(options, name, DBUS_TYPE_UINT32, "u", &value); }

static DBusMessage *call(DBusMessage *message) {
    DBusError error;
    dbus_error_init(&error);
    DBusMessage *answer = dbus_connection_send_with_reply_and_block(bus, message, 20000, &error);
    dbus_message_unref(message);
    if (!answer) fail(std::string(error.name ? error.name : "") + ": " + (error.message ? error.message : ""));
    return answer;
}

static dbus_uint32_t property(const char *name) {
    DBusMessage *m = dbus_message_new_method_call(PORTAL, PLACE, "org.freedesktop.DBus.Properties", "Get");
    dbus_message_append_args(m, DBUS_TYPE_STRING, &CAST, DBUS_TYPE_STRING, &name, DBUS_TYPE_INVALID);
    DBusError error;
    dbus_error_init(&error);
    DBusMessage *answer = dbus_connection_send_with_reply_and_block(bus, m, 20000, &error);
    dbus_message_unref(m);
    if (!answer) {
        dbus_error_free(&error);
        return 0;
    }
    dbus_uint32_t value = 0;
    DBusMessageIter i, variant;
    if (dbus_message_iter_init(answer, &i) && dbus_message_iter_get_arg_type(&i) == DBUS_TYPE_VARIANT) {
        dbus_message_iter_recurse(&i, &variant);
        if (dbus_message_iter_get_arg_type(&variant) == DBUS_TYPE_UINT32) dbus_message_iter_get_basic(&variant, &value);
    }
    dbus_message_unref(answer);
    return value;
}

static int count;

/** Sends a request and waits for the user's answer. Calls each(name, value) for every result. */
template <typename Fill, typename Each> static void request(const char *method, bool window, Fill fill, Each each) {
    std::string token = "ts3jbridge" + std::to_string(getpid()) + "_" + std::to_string(++count);
    std::string sender = dbus_bus_get_unique_name(bus) + 1;
    std::replace(sender.begin(), sender.end(), '.', '_');
    std::string handle = std::string(PLACE) + "/request/" + sender + "/" + token;
    DBusMessage *m = dbus_message_new_method_call(PORTAL, PLACE, CAST, method);
    DBusMessageIter i, options;
    dbus_message_iter_init_append(m, &i);
    if (!session.empty()) {
        const char *s = session.c_str();
        dbus_message_iter_append_basic(&i, DBUS_TYPE_OBJECT_PATH, &s);
    }
    if (window) {
        const char *none = "";
        dbus_message_iter_append_basic(&i, DBUS_TYPE_STRING, &none);
    }
    dbus_message_iter_open_container(&i, DBUS_TYPE_ARRAY, "{sv}", &options);
    text(&options, "handle_token", token);
    fill(&options);
    dbus_message_iter_close_container(&i, &options);
    dbus_message_unref(call(m));
    while (true) {
        DBusMessage *s = dbus_connection_pop_message(bus);
        if (!s) {
            if (!dbus_connection_read_write(bus, -1)) fail("The connection to D-Bus ended");
            continue;
        }
        if (dbus_message_is_signal(s, "org.freedesktop.portal.Request", "Response") && handle == dbus_message_get_path(s)) {
            dbus_uint32_t code = 2;
            DBusMessageIter r, results;
            dbus_message_iter_init(s, &r);
            dbus_message_iter_get_basic(&r, &code);
            if (code == 1) leave("cancelled");
            if (code != 0) fail(std::string(method) + " was refused");
            dbus_message_iter_next(&r);
            dbus_message_iter_recurse(&r, &results);
            for (; dbus_message_iter_get_arg_type(&results) == DBUS_TYPE_DICT_ENTRY; dbus_message_iter_next(&results)) {
                DBusMessageIter entry, value;
                const char *name;
                dbus_message_iter_recurse(&results, &entry);
                dbus_message_iter_get_basic(&entry, &name);
                dbus_message_iter_next(&entry);
                dbus_message_iter_recurse(&entry, &value);
                each(std::string(name), &value);
            }
            dbus_message_unref(s);
            return;
        }
        dbus_message_unref(s);
    }
}

/** The first thing the user picked: the number of its PipeWire node. */
static dbus_uint32_t choose() {
    DBusError error;
    dbus_error_init(&error);
    bus = dbus_bus_get_private(DBUS_BUS_SESSION, &error);
    if (!bus) fail(std::string("D-Bus: ") + (error.message ? error.message : ""));
    dbus_connection_set_exit_on_disconnect(bus, FALSE);
    dbus_bus_add_match(bus, "type='signal',interface='org.freedesktop.portal.Request',member='Response'", nullptr);
    dbus_bus_add_match(bus, "type='signal',interface='org.freedesktop.portal.Session',member='Closed'", nullptr);
    dbus_uint32_t types = property("AvailableSourceTypes") & 3, cursors = property("AvailableCursorModes"), node = 0;
    if (types == 0) fail("This desktop does not let programs record the screen");
    std::string made;
    request("CreateSession", false, [](DBusMessageIter *o) { text(o, "session_handle_token", "ts3jbridge" + std::to_string(getpid())); },
            [&](const std::string &name, DBusMessageIter *value) {
                const char *v;
                if (name == "session_handle") {
                    dbus_message_iter_get_basic(value, &v);
                    made = v;
                }
            });
    session = made;
    request("SelectSources", false, [&](DBusMessageIter *o) {
        count32(o, "types", types);
        if (cursors & 2) count32(o, "cursor_mode", 2); // drawn into the picture
    }, [](const std::string &, DBusMessageIter *) {});
    bool any = false;
    request("Start", true, [](DBusMessageIter *) {}, [&](const std::string &name, DBusMessageIter *value) {
        if (name != "streams") return;
        DBusMessageIter list, one, details;
        dbus_message_iter_recurse(value, &list);
        if (dbus_message_iter_get_arg_type(&list) != DBUS_TYPE_STRUCT) return;
        dbus_message_iter_recurse(&list, &one);
        dbus_message_iter_get_basic(&one, &node);
        any = true;
        dbus_message_iter_next(&one);
        dbus_message_iter_recurse(&one, &details);
        dbus_int32_t place[4] = {};
        int known = 0;
        for (; dbus_message_iter_get_arg_type(&details) == DBUS_TYPE_DICT_ENTRY; dbus_message_iter_next(&details)) {
            DBusMessageIter entry, v;
            const char *key;
            dbus_message_iter_recurse(&details, &entry);
            dbus_message_iter_get_basic(&entry, &key);
            dbus_message_iter_next(&entry);
            dbus_message_iter_recurse(&entry, &v);
            dbus_uint32_t type = 1;
            if ((strcmp(key, "position") == 0 || strcmp(key, "size") == 0) && dbus_message_iter_get_arg_type(&v) == DBUS_TYPE_STRUCT) {
                DBusMessageIter both;
                dbus_int32_t *to = strcmp(key, "size") == 0 ? place + 2 : place;
                dbus_message_iter_recurse(&v, &both);
                for (int i = 0; i < 2 && dbus_message_iter_get_arg_type(&both) == DBUS_TYPE_INT32; i++, dbus_message_iter_next(&both)) {
                    dbus_message_iter_get_basic(&both, to + i);
                    known++;
                }
            }
            if (strcmp(key, "source_type") == 0 && dbus_message_iter_get_arg_type(&v) == DBUS_TYPE_UINT32) {
                dbus_message_iter_get_basic(&v, &type);
                if (type == 2) kind = "window";
            }
        }
        if (known == 4) where = std::to_string(place[0]) + "," + std::to_string(place[1]) + "," + std::to_string(place[2]) + "," + std::to_string(place[3]);
    });
    if (!any) leave("cancelled");
    return node;
}

static int remote() {
    DBusMessage *m = dbus_message_new_method_call(PORTAL, PLACE, CAST, "OpenPipeWireRemote");
    DBusMessageIter i, options;
    const char *s = session.c_str();
    dbus_message_iter_init_append(m, &i);
    dbus_message_iter_append_basic(&i, DBUS_TYPE_OBJECT_PATH, &s);
    dbus_message_iter_open_container(&i, DBUS_TYPE_ARRAY, "{sv}", &options);
    dbus_message_iter_close_container(&i, &options);
    DBusMessage *answer = call(m);
    int fd = -1;
    if (!dbus_message_get_args(answer, nullptr, DBUS_TYPE_UNIX_FD, &fd, DBUS_TYPE_INVALID)) fail("The portal gave no connection to PipeWire");
    dbus_message_unref(answer);
    return fd;
}

// ---- sending the pictures

static bool writeAll(int to, const unsigned char *data, size_t n) {
    while (n > 0) {
        ssize_t w = write(to, data, n);
        if (w <= 0) return false;
        data += w;
        n -= static_cast<size_t>(w);
    }
    return true;
}

static bool gone(int to) {
    pollfd p = {to, 0, 0};
    return poll(&p, 1, 0) > 0 && (p.revents & (POLLHUP | POLLERR));
}

static void serve(int server) {
    using Clock = std::chrono::steady_clock;
    const auto still = std::chrono::milliseconds(2500); // the encoder makes a picture sharp in the first second without a change
    while (true) {
        int to = accept(server, nullptr, nullptr);
        if (to < 0) continue;
        auto next = Clock::now(), changed = next;
        unsigned long sent = 0;
        while (true) {
            std::shared_ptr<const Picture> now;
            {
                std::unique_lock<std::mutex> lock(guard);
                if (sent == number && next - changed > still) {
                    // looks now and then whether the encoder is still there
                    while (!fresh.wait_for(lock, std::chrono::seconds(1), [&] { return sent != number; }) && !gone(to)) {}
                    next = Clock::now();
                }
                if (sent != number) changed = next;
                sent = number;
                now = picture;
            }
            if (!writeAll(to, now->data(), now->size())) break;
            next += std::chrono::microseconds(1000000 / rate);
            if (next < Clock::now()) next = Clock::now(); // the encoder is slower: no pictures in reserve
            std::this_thread::sleep_until(next);
        }
        close(to);
    }
}

static void offer() {
    const char *folder = getenv("XDG_RUNTIME_DIR"); // only the user may look into it
    if (!folder) fail("XDG_RUNTIME_DIR is not set");
    path = std::string(folder) + "/ts3jbridge-video-" + std::to_string(getpid());
    sockaddr_un address = {};
    address.sun_family = AF_UNIX;
    if (path.size() >= sizeof(address.sun_path)) fail("XDG_RUNTIME_DIR is too long");
    memcpy(address.sun_path, path.c_str(), path.size() + 1);
    int server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    unlink(path.c_str());
    umask(0177);
    if (server < 0 || bind(server, reinterpret_cast<sockaddr *>(&address), sizeof(address)) != 0 || listen(server, 1) != 0) fail("No socket in XDG_RUNTIME_DIR");
    std::thread(serve, server).detach();
    printf("ready\t%d\t%d\t%s\t%s\t%s\n", width, height, kind, path.c_str(), where.c_str());
    fflush(stdout);
}

// ---- receiving the pictures

/** Copies the picture, or fits it into the size of the first one. */
static void take(const unsigned char *from, int stride, int w, int h, bool swap) {
    bool first = width == 0;
    if (first) {
        width = w;
        height = h;
    }
    std::shared_ptr<Picture> free;
    {
        std::lock_guard<std::mutex> lock(guard);
        for (auto &one : spare) {
            if (!one) one = std::make_shared<Picture>();
            if (one.use_count() == 1) free = one;
            if (free) break;
        }
    }
    if (!free) return; // cannot happen with three
    {
        Picture &into = *free;
        into.resize(static_cast<size_t>(width) * static_cast<size_t>(height) * 4);
        int tw = width, th = height;
        if (w != width || h != height) {
            double scale = std::min(static_cast<double>(width) / w, static_cast<double>(height) / h);
            tw = std::max(1, std::min(width, static_cast<int>(w * scale)));
            th = std::max(1, std::min(height, static_cast<int>(h * scale)));
            std::fill(into.begin(), into.end(), 0);
        }
        int left = (width - tw) / 2, top = (height - th) / 2;
        for (int y = 0; y < th; y++) {
            unsigned char *to = &into[(static_cast<size_t>(top + y) * static_cast<size_t>(width) + static_cast<size_t>(left)) * 4];
            const unsigned char *line = from + static_cast<long>(static_cast<long long>(y) * h / th) * stride;
            if (tw == w) {
                memcpy(to, line, static_cast<size_t>(w) * 4);
            } else {
                for (int x = 0; x < tw; x++) memcpy(to + x * 4, line + static_cast<long long>(x) * w / tw * 4, 4);
            }
            if (swap) {
                for (int x = 0; x < tw; x++) std::swap(to[x * 4], to[x * 4 + 2]);
            }
        }
        std::lock_guard<std::mutex> lock(guard);
        picture = std::move(free);
        number++;
    }
    fresh.notify_one();
    if (first) offer();
}

static void onPicture(void *) {
    pw_buffer *newest = nullptr;
    while (pw_buffer *b = pw_stream_dequeue_buffer(stream)) {
        if (newest) pw_stream_queue_buffer(stream, newest);
        newest = b;
    }
    if (!newest) return;
    spa_buffer *b = newest->buffer;
    spa_data &d = b->datas[0];
    int w = static_cast<int>(format.size.width), h = static_cast<int>(format.size.height), x = 0, y = 0;
    if (d.data && d.chunk->size > 0 && !(d.chunk->flags & SPA_CHUNK_FLAG_CORRUPTED) && w > 0 && h > 0) {
        auto *crop = static_cast<spa_meta_region *>(spa_buffer_find_meta_data(b, SPA_META_VideoCrop, sizeof(spa_meta_region)));
        if (crop && spa_meta_region_is_valid(crop)) { // the window is only a part of the picture
            int cw = static_cast<int>(crop->region.size.width), ch = static_cast<int>(crop->region.size.height);
            int cx = crop->region.position.x, cy = crop->region.position.y;
            if (cx >= 0 && cy >= 0 && cx + cw <= w && cy + ch <= h) {
                x = cx;
                y = cy;
                w = cw;
                h = ch;
            }
        }
        int stride = d.chunk->stride > 0 ? d.chunk->stride : static_cast<int>(format.size.width) * 4;
        size_t end = d.chunk->offset + (static_cast<size_t>(y) + static_cast<size_t>(h) - 1) * static_cast<size_t>(stride) + static_cast<size_t>(x + w) * 4;
        if (end <= d.maxsize) {
            take(static_cast<unsigned char *>(d.data) + d.chunk->offset + static_cast<long>(y) * stride + x * 4, stride, w, h,
                    format.format == SPA_VIDEO_FORMAT_RGBx || format.format == SPA_VIDEO_FORMAT_RGBA);
        }
    }
    pw_stream_queue_buffer(stream, newest);
}

static void onFormat(void *, uint32_t id, const spa_pod *param) {
    if (!param || id != SPA_PARAM_Format) return;
    uint32_t type, subtype;
    if (spa_format_parse(param, &type, &subtype) < 0 || type != SPA_MEDIA_TYPE_video || subtype != SPA_MEDIA_SUBTYPE_raw) return;
    spa_format_video_raw_parse(param, &format);
    unsigned char space[1024];
    spa_pod_builder b;
    spa_pod_builder_init(&b, space, sizeof(space));
    const spa_pod *wishes[2];
    // pictures in memory; without this they may stay on the graphics card
    wishes[0] = static_cast<spa_pod *>(spa_pod_builder_add_object(&b, SPA_TYPE_OBJECT_ParamBuffers, SPA_PARAM_Buffers,
            SPA_PARAM_BUFFERS_dataType, SPA_POD_CHOICE_FLAGS_Int((1 << SPA_DATA_MemPtr) | (1 << SPA_DATA_MemFd))));
    wishes[1] = static_cast<spa_pod *>(spa_pod_builder_add_object(&b, SPA_TYPE_OBJECT_ParamMeta, SPA_PARAM_Meta,
            SPA_PARAM_META_type, SPA_POD_Id(SPA_META_VideoCrop), SPA_PARAM_META_size, SPA_POD_Int(static_cast<int>(sizeof(spa_meta_region)))));
    pw_stream_update_params(stream, wishes, 2);
}

static void onState(void *, pw_stream_state old, pw_stream_state now, const char *error) {
    if (now == PW_STREAM_STATE_ERROR) {
        if (width == 0) fail(std::string("PipeWire: ") + (error ? error : ""));
        leave("");
    }
    if (now == PW_STREAM_STATE_UNCONNECTED && old != PW_STREAM_STATE_CONNECTING) leave(""); // sharing was stopped
}

static void onTime(void *, uint64_t) { // the desktop has a button for stopping, too
    if (!dbus_connection_read_write(bus, 0)) leave("");
    while (DBusMessage *m = dbus_connection_pop_message(bus)) {
        bool closed = dbus_message_is_signal(m, "org.freedesktop.portal.Session", "Closed") && session == dbus_message_get_path(m);
        dbus_message_unref(m);
        if (closed) leave("");
    }
}

static void commands() {
    char line[64];
    while (fgets(line, sizeof(line), stdin)) {
        int r;
        if (sscanf(line, "rate %d", &r) == 1 && r >= 1 && r <= 240) rate = r;
    }
    leave("");
}

/** With the most pictures a second that are wanted: making more only costs the graphics card. */
int main(int argc, char **argv) {
    int wanted = argc > 1 ? atoi(argv[1]) : 0;
    uint32_t limit = wanted >= 1 && wanted <= 240 ? static_cast<uint32_t>(wanted) : 60;
    rate = std::min(rate.load(), static_cast<int>(limit));
    signal(SIGPIPE, SIG_IGN);
    std::thread(commands).detach();
    dbus_threads_init_default();
    dbus_uint32_t node = choose();
    int fd = remote();
    pw_init(&argc, &argv);
    loop = pw_main_loop_new(nullptr);
    pw_context *context = pw_context_new(pw_main_loop_get_loop(loop), nullptr, 0);
    pw_core *core = context ? pw_context_connect_fd(context, fd, nullptr, 0) : nullptr;
    if (!core) fail("PipeWire does not answer");
    static pw_stream_events events = {};
    events.version = PW_VERSION_STREAM_EVENTS;
    events.state_changed = onState;
    events.param_changed = onFormat;
    events.process = onPicture;
    stream = pw_stream_new(core, "TeamSpeak video", pw_properties_new(PW_KEY_MEDIA_TYPE, "Video", PW_KEY_MEDIA_CATEGORY, "Capture", PW_KEY_MEDIA_ROLE, "Screen", nullptr));
    spa_hook hook = {};
    pw_stream_add_listener(stream, &hook, &events, nullptr);
    unsigned char space[1024];
    spa_pod_builder b;
    spa_pod_builder_init(&b, space, sizeof(space));
    spa_rectangle usual = {1920, 1080}, least = {1, 1}, most = {16384, 16384};
    spa_fraction any = {0, 1}, normal = {limit, 1}, none = {0, 1}, fast = {limit, 1};
    const spa_pod *formats[1];
    formats[0] = static_cast<spa_pod *>(spa_pod_builder_add_object(&b, SPA_TYPE_OBJECT_Format, SPA_PARAM_EnumFormat,
            SPA_FORMAT_mediaType, SPA_POD_Id(SPA_MEDIA_TYPE_video), SPA_FORMAT_mediaSubtype, SPA_POD_Id(SPA_MEDIA_SUBTYPE_raw),
            SPA_FORMAT_VIDEO_format, SPA_POD_CHOICE_ENUM_Id(5, SPA_VIDEO_FORMAT_BGRx, SPA_VIDEO_FORMAT_BGRx, SPA_VIDEO_FORMAT_BGRA, SPA_VIDEO_FORMAT_RGBx, SPA_VIDEO_FORMAT_RGBA),
            SPA_FORMAT_VIDEO_size, SPA_POD_CHOICE_RANGE_Rectangle(&usual, &least, &most),
            SPA_FORMAT_VIDEO_framerate, SPA_POD_Fraction(&any),
            SPA_FORMAT_VIDEO_maxFramerate, SPA_POD_CHOICE_RANGE_Fraction(&normal, &none, &fast)));
    if (pw_stream_connect(stream, PW_DIRECTION_INPUT, node, static_cast<pw_stream_flags>(PW_STREAM_FLAG_AUTOCONNECT | PW_STREAM_FLAG_MAP_BUFFERS), formats, 1) < 0) fail("PipeWire refused");
    spa_source *timer = pw_loop_add_timer(pw_main_loop_get_loop(loop), onTime, nullptr);
    timespec often = {0, 200000000};
    pw_loop_update_timer(pw_main_loop_get_loop(loop), timer, &often, &often, false);
    pw_main_loop_run(loop);
    leave("");
}
