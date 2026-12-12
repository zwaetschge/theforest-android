// Host regression test. Run with sh tests/wasapi_pump.sh from the project root.
#include "../runtime/src/wasapi.c"
#include <assert.h>
#include <setjmp.h>

static jmp_buf done;
static int queued;
int test_period = 1024;
static float samples[2][1920 * CH];
static client_t clients[2];

void w64_log(const char *fmt, ...) { (void)fmt; }
uint64_t w64_now_ns(void) { return 1000000000; }
void w64_sem_release(uint64_t h) { (void)h; }

int __wrap_clock_nanosleep(clockid_t id, int flags, const struct timespec *req, struct timespec *rem)
{
    longjmp(done, 1);
}

static void tick(int first, int second, int q, int expect)
{
    queued = q;
    for (int i = 0; i < 2; ++i) {
        client_t *cl = &clients[i];
        cl->rd = 0;
        cl->fill = i ? second : first;
        cl->last_write_ns = w64_now_ns() - 10000000;
    }
    if (!setjmp(done)) master_pump_thread(NULL);
    assert(queued == q + expect);
    assert(clients[0].fill == first - (first < expect ? first : expect));
    assert(clients[1].fill == second - (second < expect ? second : expect));
}

/* Exercise the actual WASAPI write path and pump in 240-frame ticks,
 * starting near the ring end so writes also cross the staging buffer. */
static float noise(uint32_t index)
{
    uint32_t x = (index + 1) * 2654435761u;
    x ^= x >> 16;
    x *= 2246822519u;
    return ((int)(x >> 16) - 32768) / 262144.0f;
}

enum source { SINGLE, DOUBLE, SILENT, REPEATED, EARLY, LATE, MIX_ONLY };
static void check_repeat(enum source mode)
{
    const int count = mode == DOUBLE || mode == MIX_ONLY ? 2 : 1;
    g_num_clients = count;
    memset(&sink_probe, 0, sizeof sink_probe);
    for (int k = 0; k < count; ++k) {
        client_t *cl = &clients[k];
        CPU cpu = {.rcx = (uintptr_t)cl};
        Reset_(&cpu);
        cl->wr = cl->rd = 1880;
        cl->fmt_float = k == 0;
        cl->frame_bytes = CH * (k ? sizeof(int16_t) : sizeof(float));
    }
    for (unsigned base = 0; base < 12288; base += 240) {
        for (int k = 0; k < count; ++k) {
            client_t *cl = &clients[k];
            sub_t render = {.cl = cl};
            uint64_t address = 0;
            CPU cpu = {.rcx = (uintptr_t)&render, .rdx = 240, .r8 = (uintptr_t)&address};
            GetBuffer_(&cpu);
            assert(cpu.rax == 0 && address);
            for (unsigned j = 0; j < 240; ++j) {
                unsigned t = base + j;
                float x = noise(t + 17000*k);
                if (mode == REPEATED || mode == EARLY || mode == LATE)
                    x = noise(t % (mode == REPEATED ? 4096 : mode == EARLY ? 4095 : 4097));
                if (mode == MIX_ONLY)
                    x = k ? -noise(t + 30000) : noise(t + 30000) + noise(t % 4096);
                if (k) {
                    int16_t v[2] = {(int16_t)(x * 32768), (int16_t)(-x * 32768)};
                    memcpy((void *)(uintptr_t)(address + j*4), v, sizeof v);
                } else {
                    float v[2] = {x, -x};
                    memcpy((void *)(uintptr_t)(address + j*8), v, sizeof v);
                }
            }
            cpu.r8 = mode == SILENT ? 2 : 0;
            ReleaseBuffer_(&cpu);
            assert(cpu.rax == 0);
        }
        queued = 2100;
        if (!setjmp(done)) master_pump_thread(NULL);
        assert(queued == 2340);
    }
    for (int k = 0; k <= count; ++k) {
        repeat_probe_t *p = k == count ? &sink_probe : &clients[k].input_probe;
        unsigned hits, active, quiet;
        repeat_counts(p, &hits, &active, &quiet);
        assert(active == (mode == SILENT ? 0 : 8));
        assert(quiet == (mode == SILENT ? 8 : 0));
        assert(hits == ((mode == REPEATED || (mode == MIX_ONLY && k == count)) ? 8 : 0));
        assert(!p->hits && !p->active && !p->quiet && p->frames == 12480);
    }
}

int main(void)
{
    g_num_clients = 2;
    for (int i = 0; i < 2; ++i) {
        client_t *cl = g_clients[i] = &clients[i];
        pthread_mutex_init(&cl->mu, NULL);
        cl->started = cl->fmt_float = 1;
        cl->fmt_ch = CH;
        cl->frame_bytes = CH * sizeof(float);
        cl->buf_frames = 1920;
        cl->ring = (uint8_t *)samples[i];
        cl->volume = 1;
    }
    tick(0, 960, 3360, 240);
    tick(960, 0, 3360, 240);
    tick(960, 960, 3360, 240);
    tick(120, 120, 3360, 0);
    tick(0, 120, 0, 120);
    tick(960, 960, 0, 480);
    tick(0, 240, 1440, 240);
    tick(0, 960, 2100, 240);
    tick(960, 960, 4800, 0);
    test_period = 192;
    tick(960, 0, 1600, 240);
    test_period = 2883;
    tick(0, 960, 3300, 480);
    tick(960, 960, 8649, 0);
    test_period = 0;
    tick(960, 960, 2100, 480);
    puts("WASAPI pump PASS");
    for (int mode = SINGLE; mode <= MIX_ONLY; ++mode) check_repeat(mode);
    puts("lag4096 PASS: single, dual, silent, repeated, lag4095, lag4097, mix-only");
}

int *test_queue(void) { return &queued; }
void w64_register(const w64_export_t *tab) {}
uint64_t w64_hostfn(const char *name, w64_fn fn) { abort(); }
int utf8_to_w16(const char *s, uint16_t *out, int cap) { abort(); }
