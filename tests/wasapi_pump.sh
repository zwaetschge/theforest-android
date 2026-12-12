#!/bin/sh
set -eu
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cat > "$tmp/sink.c" <<'C'
extern int *test_queue(void);
int w64_audio_sink_open(int rate, int channels) { return 0; }
extern int test_period;
int w64_audio_sink_period(void) { return test_period; }
int w64_audio_sink_queued(void) { return *test_queue(); }
void w64_audio_sink_write(const float *frames, int n) { *test_queue() += n; }
C
cc -Iruntime/include -ffunction-sections -fdata-sections tests/wasapi_pump.c "$tmp/sink.c" \
    -pthread -Wl,--gc-sections,--wrap=clock_nanosleep -o "$tmp/test"
"$tmp/test"
