// Talks to the Spotify app of this computer for the module "Listen Together", over the D-Bus interface for media
// players (MPRIS). No Spotify API, no account data, no network access of its own. Ends as soon as its input is closed.
//
// In (tab separated):  play | pause | seek <ms>
//                      start <album id> <track number> <ms> <1 plays, 0 paused> <title> <album title> <track id>
// Out (tab separated): none | state <1/0> <position ms> <length ms> <track number> <album id> <title> <artist> <album title> <track id>
//                      started | failed <why>
// Both ids may be empty. Spotify tells only the id of the track here; people with Windows only know the one of the album.
#include <dbus/dbus.h>
#include <poll.h>
#include <unistd.h>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <string>
#include <thread>
#include <vector>

static const char *PLACE = "/org/mpris/MediaPlayer2";
static const char *PLAYER = "org.mpris.MediaPlayer2.Player";
static const char *PROPERTIES = "org.freedesktop.DBus.Properties";
static const std::string PREFIX = "org.mpris.MediaPlayer2.spotify";

static DBusConnection *bus;
static std::string app; // the name of Spotify on the bus, empty if it is closed
static std::string input;
static std::deque<std::string> commands;
static bool ended;

struct State {
    bool there = false, playing = false;
    int64_t position = 0, length = 0; // microseconds
    int64_t number = 0;
    std::string path, title, artist, album, track;
};

static int64_t now() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

static void rest(int ms) { std::this_thread::sleep_for(std::chrono::milliseconds(ms)); }

// ---- D-Bus

/** Null if it did not work. */
static DBusMessage *call(DBusMessage *message) {
    DBusError error;
    dbus_error_init(&error);
    DBusMessage *answer = dbus_connection_send_with_reply_and_block(bus, message, 2000, &error);
    dbus_message_unref(message);
    if (dbus_error_is_set(&error)) dbus_error_free(&error);
    return answer;
}

static DBusMessage *message(const char *interface, const char *method) {
    DBusMessage *m = dbus_message_new_method_call(app.c_str(), PLACE, interface, method);
    dbus_message_set_auto_start(m, FALSE);
    return m;
}

static bool tell(DBusMessage *m) {
    DBusMessage *answer = call(m);
    if (answer) dbus_message_unref(answer);
    return answer != nullptr;
}

static bool tell(const char *method) { return tell(message(PLAYER, method)); }

static bool isApp(const std::string &name) { return name == PREFIX || name.compare(0, PREFIX.size() + 1, PREFIX + ".") == 0; }

static void find() {
    app.clear();
    DBusMessage *answer = call(dbus_message_new_method_call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "ListNames"));
    if (!answer) return;
    char **names = nullptr;
    int count = 0;
    if (dbus_message_get_args(answer, nullptr, DBUS_TYPE_ARRAY, DBUS_TYPE_STRING, &names, &count, DBUS_TYPE_INVALID)) {
        for (int i = 0; i < count && app.empty(); i++)
            if (isApp(names[i])) app = names[i];
        dbus_free_string_array(names);
    }
    dbus_message_unref(answer);
}

/** Texts come from strangers: one line without the separator. */
static std::string clean(std::string text) {
    for (char &c : text)
        if (static_cast<unsigned char>(c) < 32) c = ' ';
    return text;
}

static std::string text(DBusMessageIter *value) {
    int type = dbus_message_iter_get_arg_type(value);
    if (type == DBUS_TYPE_STRING || type == DBUS_TYPE_OBJECT_PATH) {
        const char *s = "";
        dbus_message_iter_get_basic(value, &s);
        return s;
    }
    if (type != DBUS_TYPE_ARRAY || dbus_message_iter_get_element_type(value) != DBUS_TYPE_STRING) return "";
    std::string all;
    DBusMessageIter item;
    for (dbus_message_iter_recurse(value, &item); dbus_message_iter_get_arg_type(&item) == DBUS_TYPE_STRING; dbus_message_iter_next(&item))
        all += (all.empty() ? "" : ", ") + text(&item);
    return all;
}

/** Spotify has changed the types more than once. */
static int64_t whole(DBusMessageIter *value) {
    DBusBasicValue v;
    memset(&v, 0, sizeof v);
    int type = dbus_message_iter_get_arg_type(value);
    if (!dbus_type_is_basic(type) || type == DBUS_TYPE_STRING || type == DBUS_TYPE_OBJECT_PATH) return 0;
    dbus_message_iter_get_basic(value, &v);
    switch (type) {
        case DBUS_TYPE_INT32: return v.i32;
        case DBUS_TYPE_UINT32: return v.u32;
        case DBUS_TYPE_INT64: return v.i64;
        case DBUS_TYPE_UINT64: return static_cast<int64_t>(v.u64);
        case DBUS_TYPE_DOUBLE: return static_cast<int64_t>(v.dbl);
        default: return 0;
    }
}

template <typename F> static void entries(DBusMessageIter *dictionary, F each) {
    if (dbus_message_iter_get_arg_type(dictionary) != DBUS_TYPE_ARRAY) return;
    DBusMessageIter entry, inside, value;
    for (dbus_message_iter_recurse(dictionary, &entry); dbus_message_iter_get_arg_type(&entry) == DBUS_TYPE_DICT_ENTRY; dbus_message_iter_next(&entry)) {
        dbus_message_iter_recurse(&entry, &inside);
        std::string name = text(&inside);
        dbus_message_iter_next(&inside);
        if (dbus_message_iter_get_arg_type(&inside) != DBUS_TYPE_VARIANT) continue;
        dbus_message_iter_recurse(&inside, &value);
        each(name, &value);
    }
}

static bool isId(const std::string &id) {
    if (id.size() != 22) return false;
    for (char c : id)
        if (!isalnum(static_cast<unsigned char>(c))) return false;
    return true;
}

/** From /com/spotify/track/<id>, spotify:track:<id> or https://open.spotify.com/track/<id>; not for adverts and podcasts. */
static std::string trackIn(const std::string &address) {
    size_t at = address.find("track");
    std::string id = at == std::string::npos || at + 28 > address.size() ? "" : address.substr(at + 6, 22);
    return isId(id) ? id : "";
}

static State state() {
    State s;
    if (app.empty()) find();
    if (app.empty()) return s;
    DBusMessage *m = message(PROPERTIES, "GetAll");
    dbus_message_append_args(m, DBUS_TYPE_STRING, &PLAYER, DBUS_TYPE_INVALID);
    DBusMessage *answer = call(m);
    if (!answer) {
        app.clear(); // closed, or another one was started
        return s;
    }
    DBusMessageIter all;
    if (dbus_message_iter_init(answer, &all))
        entries(&all, [&s](const std::string &name, DBusMessageIter *value) {
            if (name == "PlaybackStatus") s.playing = text(value) == "Playing";
            if (name == "Position") s.position = whole(value);
            if (name == "Metadata")
                entries(value, [&s](const std::string &key, DBusMessageIter *v) {
                    if (key == "mpris:trackid") s.path = text(v);
                    if (key == "mpris:length") s.length = whole(v);
                    if (key == "xesam:trackNumber") s.number = whole(v);
                    if (key == "xesam:title") s.title = clean(text(v));
                    if (key == "xesam:artist") s.artist = clean(text(v));
                    if (key == "xesam:album") s.album = clean(text(v));
                    if (key == "xesam:url" && s.track.empty()) s.track = trackIn(text(v));
                });
        });
    dbus_message_unref(answer);
    if (std::string id = trackIn(s.path); !id.empty()) s.track = id;
    s.there = !s.title.empty();
    return s;
}

// ---- commands

/** False once the input is closed. */
static bool listen(int ms) {
    pollfd p{0, POLLIN, 0};
    if (!ended && poll(&p, 1, ms) > 0) {
        char part[4096];
        ssize_t n = read(0, part, sizeof part);
        if (n <= 0) ended = true;
        else input.append(part, static_cast<size_t>(n));
        for (size_t end; (end = input.find('\n')) != std::string::npos; input.erase(0, end + 1)) commands.push_back(input.substr(0, end));
    }
    return !ended;
}

static bool interrupted() {
    listen(0);
    return ended || !commands.empty();
}

static bool seek(int64_t ms) {
    State s = state();
    if (!s.there) return false;
    dbus_int64_t to = ms * 1000;
    if (dbus_validate_path(s.path.c_str(), nullptr)) {
        const char *path = s.path.c_str();
        DBusMessage *m = message(PLAYER, "SetPosition");
        dbus_message_append_args(m, DBUS_TYPE_OBJECT_PATH, &path, DBUS_TYPE_INT64, &to, DBUS_TYPE_INVALID);
        return tell(m);
    }
    dbus_int64_t by = to - s.position; // some versions give the track as a text that is no path
    DBusMessage *m = message(PLAYER, "Seek");
    dbus_message_append_args(m, DBUS_TYPE_INT64, &by, DBUS_TYPE_INVALID);
    return tell(m);
}

static bool open(const std::string &address) {
    const char *a = address.c_str();
    DBusMessage *m = message(PLAYER, "OpenUri");
    dbus_message_append_args(m, DBUS_TYPE_STRING, &a, DBUS_TYPE_INVALID);
    return tell(m);
}

static void shuffleOff() {
    const char *name = "Shuffle";
    dbus_bool_t off = FALSE;
    DBusMessage *m = message(PROPERTIES, "Set");
    DBusMessageIter arguments, value;
    dbus_message_iter_init_append(m, &arguments);
    dbus_message_iter_append_basic(&arguments, DBUS_TYPE_STRING, &PLAYER);
    dbus_message_iter_append_basic(&arguments, DBUS_TYPE_STRING, &name);
    dbus_message_iter_open_container(&arguments, DBUS_TYPE_VARIANT, "b", &value);
    dbus_message_iter_append_basic(&value, DBUS_TYPE_BOOLEAN, &off);
    dbus_message_iter_close_container(&arguments, &value);
    tell(m);
}

template <typename F> static bool until(int64_t end, F reached) {
    while (now() < end && !interrupted()) {
        if (reached(state())) return true;
        rest(80);
    }
    return false;
}

/** @return null if it plays, otherwise why not */
static const char *start(const std::string &albumId, int number, int64_t position, bool play, const std::string &title, const std::string &album,
                         const std::string &track) {
    int64_t begun = now();
    if (app.empty()) find();
    if (app.empty()) return "not-running";
    auto wanted = [&](const State &s) { return s.playing && (isId(track) ? s.track == track : s.title == title && s.album == album); };
    bool there = false;
    if (isId(track)) {
        if (!open("spotify:track:" + track)) return "Spotify did not answer";
        there = until(begun + 8000, wanted);
    } else if (isId(albumId)) { // an album starts with its first song, so skip to the right one
        shuffleOff();
        if (!open("spotify:album:" + albumId)) return "Spotify did not answer";
        there = until(begun + 6000, [&](const State &s) { return s.playing && s.album == album && (s.number <= 1 || s.title == title); });
        for (int i = 0; there && i < number + 5; i++) {
            State s = state();
            if (wanted(s)) break;
            if (s.album != album || !tell("Next")) there = false;
            else until(now() + 1500, [&](const State &n) { return n.path != s.path; });
            if (interrupted()) break;
        }
        there = there && until(now() + 1000, wanted);
    } else {
        return "no-album";
    }
    if (!there) {
        if (interrupted()) return "newer";
        tell("Pause"); // better nothing than something else
        return "not-found";
    }
    if (play) position += now() - begun;
    if (position > 1500) seek(position);
    if (!play) tell("Pause");
    return nullptr;
}

static void obey(const std::string &command) {
    std::vector<std::string> w;
    size_t from = 0;
    for (size_t tab; (tab = command.find('\t', from)) != std::string::npos; from = tab + 1) w.push_back(command.substr(from, tab - from));
    w.push_back(command.substr(from));
    if (w[0] == "start") {
        const char *problem = w.size() < 7 ? "wrong command"
                                           : start(w[1], atoi(w[2].c_str()), atoll(w[3].c_str()), w[4] == "1", w[5], w[6], w.size() > 7 ? w[7] : "");
        if (problem) printf("failed\t%s\n", problem);
        else puts("started");
        return;
    }
    if (app.empty()) find();
    if (app.empty()) return;
    if (w[0] == "play") tell("Play");
    if (w[0] == "pause") tell("Pause");
    if (w[0] == "seek" && w.size() > 1) seek(atoll(w[1].c_str()));
}

int main() {
    setvbuf(stdout, nullptr, _IOLBF, 0);
    bus = dbus_bus_get(DBUS_BUS_SESSION, nullptr);
    if (!bus) {
        fputs("There is no D-Bus session\n", stderr);
        return 1;
    }
    dbus_connection_set_exit_on_disconnect(bus, TRUE);
    while (true) {
        while (!commands.empty()) {
            std::string c = commands.front();
            commands.pop_front();
            obey(c);
        }
        if (ended) return 0;
        State s = state();
        if (!s.there) puts("none");
        else
            printf("state\t%d\t%lld\t%lld\t%lld\t\t%s\t%s\t%s\t%s\n", s.playing, static_cast<long long>(s.position / 1000), static_cast<long long>(s.length / 1000),
                   static_cast<long long>(s.number), s.title.c_str(), s.artist.c_str(), s.album.c_str(), s.track.c_str());
        listen(400);
        dbus_connection_read_write_dispatch(bus, 0); // signals nobody needs would pile up
    }
}
