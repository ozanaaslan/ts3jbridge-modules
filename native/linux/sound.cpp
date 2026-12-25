// The sound of the computer without one program, or of one program only. PulseAudio, and PipeWire in its place, can
// record what a single program plays; so every program is recorded by itself and mixed here.
#include "sound.h"
#include <pulse/pulseaudio.h>
#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <deque>
#include <map>
#include <memory>
#include <vector>

static const size_t WAIT = 3840;     // samples of each side collected before a program is heard: 80 ms
static const size_t LONGEST = 7680;  // it grows up to 160 ms if that is too short
static const size_t MOST = 14400;    // more than 300 ms late: catch up

struct Program {
    pa_stream *stream = nullptr;
    uint32_t sink = 0;
    std::deque<int16_t> waiting; // both sides alternate
    bool heard = false;
    size_t reserve = WAIT;
    pa_usec_t dry = 0; // when it ran out
};

static pa_mainloop_api *api;
static pa_context *context;
static std::map<uint32_t, std::unique_ptr<Program>> programs;
static bool only;
static long wanted;
static pa_usec_t begin;
static unsigned long long written;

/** Whether the process is the wanted one or was started by it: browsers play in processes of their own. */
static bool belongs(long process) {
    for (int depth = 0; process > 1 && depth < 32; depth++) {
        if (process == wanted) return true;
        char path[64], line[512];
        snprintf(path, sizeof(path), "/proc/%ld/stat", process);
        FILE *f = fopen(path, "r");
        if (!f) return false;
        size_t n = fread(line, 1, sizeof(line) - 1, f);
        fclose(f);
        line[n] = 0;
        char *end = nullptr;
        for (char *c = line; *c; c++) {
            if (*c == ')') end = c; // names may contain anything
        }
        char state;
        if (!end || sscanf(end + 1, " %c %ld", &state, &process) != 2) return false;
    }
    return false;
}

static void close(Program &p) {
    if (!p.stream) return;
    pa_stream_set_read_callback(p.stream, nullptr, nullptr);
    pa_stream_disconnect(p.stream);
    pa_stream_unref(p.stream);
    p.stream = nullptr;
}

static void onData(pa_stream *s, size_t, void *data) {
    auto *p = static_cast<Program *>(data);
    while (pa_stream_readable_size(s) > 0) {
        const void *bytes = nullptr;
        size_t n = 0;
        if (pa_stream_peek(s, &bytes, &n) < 0 || n == 0) return;
        auto *samples = static_cast<const int16_t *>(bytes);
        if (p->dry && pa_rtclock_now() - p->dry < 100000) p->reserve = std::min(LONGEST, p->reserve + 960); // it had not paused, it was late
        p->dry = 0;
        if (samples) p->waiting.insert(p->waiting.end(), samples, samples + n / 2);
        pa_stream_drop(s);
    }
    if (p->waiting.size() / 2 > MOST) p->waiting.erase(p->waiting.begin(), p->waiting.end() - static_cast<long>(p->reserve * 2));
}

static void record(uint32_t input, uint32_t monitor) {
    auto found = programs.find(input);
    if (found == programs.end() || found->second->stream) return;
    Program &p = *found->second;
    pa_sample_spec format = {PA_SAMPLE_S16LE, 48000, 2};
    pa_buffer_attr buffer = {static_cast<uint32_t>(-1), static_cast<uint32_t>(-1), static_cast<uint32_t>(-1), static_cast<uint32_t>(-1), 1920 /* 10 ms */};
    p.stream = pa_stream_new(context, "Shared sound", &format, nullptr);
    if (!p.stream) return;
    pa_stream_set_monitor_stream(p.stream, input);
    pa_stream_set_read_callback(p.stream, onData, &p);
    char device[16];
    snprintf(device, sizeof(device), "%u", monitor);
    auto flags = static_cast<pa_stream_flags_t>(PA_STREAM_DONT_MOVE | PA_STREAM_ADJUST_LATENCY | PA_STREAM_DONT_INHIBIT_AUTO_SUSPEND);
    if (pa_stream_connect_record(p.stream, device, &buffer, flags) < 0) close(p);
}

static void onSink(pa_context *, const pa_sink_info *sink, int, void *data) {
    if (sink) record(static_cast<uint32_t>(reinterpret_cast<uintptr_t>(data)), sink->monitor_source);
}

static void ask(pa_operation *o) {
    if (o) pa_operation_unref(o);
}

static void onInput(pa_context *, const pa_sink_input_info *input, int, void *) {
    if (!input) return;
    const char *process = pa_proplist_gets(input->proplist, PA_PROP_APPLICATION_PROCESS_ID);
    if (belongs(process ? atol(process) : 0) != only) return;
    auto &p = programs[input->index];
    if (!p) p.reset(new Program());
    if (p->stream && (p->sink != input->sink || !PA_STREAM_IS_GOOD(pa_stream_get_state(p->stream)))) close(*p); // plays on another device now
    p->sink = input->sink;
    if (!p->stream) ask(pa_context_get_sink_info_by_index(context, input->sink, onSink, reinterpret_cast<void *>(static_cast<uintptr_t>(input->index))));
}

static void onChange(pa_context *, pa_subscription_event_type_t type, uint32_t index, void *) {
    if ((type & PA_SUBSCRIPTION_EVENT_TYPE_MASK) == PA_SUBSCRIPTION_EVENT_REMOVE) {
        auto found = programs.find(index);
        if (found != programs.end()) {
            close(*found->second);
            programs.erase(found);
        }
    } else {
        ask(pa_context_get_sink_input_info(context, index, onInput, nullptr));
    }
}

/** Writes as much as time has passed; while nothing plays that is silence. */
static void onTime(pa_mainloop_api *, pa_time_event *event, const struct timeval *, void *) {
    unsigned long long due = (pa_rtclock_now() - begin) * 48 / 1000;
    size_t frames = static_cast<size_t>(due - written);
    std::vector<int> sum(frames * 2, 0);
    for (auto &entry : programs) {
        Program &p = *entry.second;
        if (!p.heard && p.waiting.size() / 2 < p.reserve) continue;
        size_t n = std::min(sum.size(), p.waiting.size());
        for (size_t i = 0; i < n; i++) sum[i] += p.waiting[i];
        p.waiting.erase(p.waiting.begin(), p.waiting.begin() + static_cast<long>(n));
        p.heard = n == sum.size();
        if (!p.heard) p.dry = pa_rtclock_now(); // collect again
    }
    std::vector<int16_t> out(sum.size());
    for (size_t i = 0; i < sum.size(); i++) out[i] = static_cast<int16_t>(std::max(-32768, std::min(32767, sum[i])));
    fwrite(out.data(), 4, frames, stdout);
    if (fflush(stdout) != 0) exit(0); // nobody listens any more
    written = due;
    pa_context_rttime_restart(context, event, pa_rtclock_now() + 20000);
}

static void onState(pa_context *c, void *) {
    switch (pa_context_get_state(c)) {
    case PA_CONTEXT_READY: {
        pa_context_set_subscribe_callback(c, onChange, nullptr);
        ask(pa_context_subscribe(c, PA_SUBSCRIPTION_MASK_SINK_INPUT, nullptr, nullptr));
        ask(pa_context_get_sink_input_info_list(c, onInput, nullptr));
        begin = pa_rtclock_now();
        pa_context_rttime_new(c, begin + 20000, onTime, nullptr);
        break;
    }
    case PA_CONTEXT_FAILED:
    case PA_CONTEXT_TERMINATED:
        fprintf(stderr, "PulseAudio: %s\n", pa_strerror(pa_context_errno(c)));
        api->quit(api, 1);
        break;
    default:
        break;
    }
}

int sound(bool include, long process) {
    only = include;
    wanted = process;
    pa_mainloop *loop = pa_mainloop_new();
    api = pa_mainloop_get_api(loop);
    context = pa_context_new(api, "TeamSpeak video");
    pa_context_set_state_callback(context, onState, nullptr);
    if (pa_context_connect(context, nullptr, PA_CONTEXT_NOAUTOSPAWN, nullptr) < 0) {
        fprintf(stderr, "PulseAudio: %s\n", pa_strerror(pa_context_errno(context)));
        return 1;
    }
    int result = 1;
    pa_mainloop_run(loop, &result);
    return result;
}
