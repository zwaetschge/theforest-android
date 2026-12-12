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
}

int *test_queue(void) { return &queued; }
void w64_register(const w64_export_t *tab) {}
uint64_t w64_hostfn(const char *name, w64_fn fn) { abort(); }
int utf8_to_w16(const char *s, uint16_t *out, int cap) { abort(); }
