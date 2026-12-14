/* Nordstjernen — fragmented-MP4 AAC playback over AAudio for the engine's
 * audio command protocol (open/reload/play/seek/volume/...; see
 * src/audio/main.c for the desktop reference implementation). */

#include "ns_audio.h"

#include <aaudio/AAudio.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#include <android/log.h>

#include "media_os.h"

#define LOG_TAG "nordstjernen-audio"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

#define NS_AUD_POLL_MS     20
#define NS_AUD_RING_MAX_MS 600
#define NS_AUD_HIGH_MS     240
#define NS_AUD_KEEP_MS     120
#define NS_AUD_PREBUF_MS   150
#define NS_AUD_POS_MS      250
#define NS_AUD_MOOV_MAX    (4u * 1024u * 1024u)
#define NS_AUD_OPEN_MAX    8

typedef struct ns_sample {
    off_t  off;
    int    size;
    double pts;
} ns_sample;

typedef struct ns_frag_sample {
    uint32_t dur;
    uint32_t size;
} ns_frag_sample;

typedef struct ns_player {
    struct ns_player *next;
    void     *page;
    void     *renderer;
    char      token[24];
    char      path[4096];
    int       fd;
    off_t     parse_pos;
    off_t     post_moov_pos;
    int       moov_done;
    int       moov_failed;
    uint32_t  timescale;
    uint8_t   asc[64];
    int       asc_len;
    int       rate;
    int       channels;
    ns_os_adec *dec;

    int            frag_pending;
    off_t          frag_moof_start;
    long long      frag_base_units;
    uint32_t       frag_total_dur;
    uint32_t       frag_total_size;
    int32_t        frag_data_off;
    uint32_t       tfhd_flags;
    off_t          tfhd_base;
    off_t          prev_frag_end;
    int            have_base_time;
    int            frag_n;
    ns_frag_sample *trun;
    int            trun_cap;
    ns_sample *queue;
    int        q_head;
    int        q_len;
    int        q_cap;

    AAudioStream *ao;
    float    *ring;
    size_t    ring_cap;
    size_t    ring_rd;
    size_t    ring_fill;
    double    ring_head_pts;
    int       clock_set;
    double    clock_media;
    long long clock_frame;

    int       playing;
    int       started;
    int       seek_pending;
    double    seek_target;
    unsigned  seek_serial;
    double    timeline_offset;
    float     volume;
    int       loop;
    int       incomplete;
    int       ended_reported;
    int       dead;
    double    last_pos_wall;
} ns_player;

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static ns_player *g_players;
static ns_audio_feedback_fn g_feedback;

struct ns_cmd {
    struct ns_cmd *next;
    void    *page;
    void    *renderer;
    char     line[];
};

struct ns_out {
    struct ns_out *next;
    void    *renderer;
    char     line[256];
};

static struct ns_cmd *g_cmd_head, *g_cmd_tail;
static struct ns_out *g_out_head, *g_out_tail;
static pthread_t g_worker;
static int g_worker_running;

void
ns_audio_set_feedback(ns_audio_feedback_fn cb)
{
    g_feedback = cb;
}

static double
ns_aud_now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec * 1000.0 + (double)ts.tv_nsec / 1e6;
}

static void
ns_aud_feedback(ns_player *p, const char *fmt, ...)
{
    if (!p->renderer) return;
    char line[256];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(line, sizeof line, fmt, ap);
    va_end(ap);
    size_t len = strlen(line);
    struct ns_out *o = malloc(sizeof *o);
    if (!o) return;
    memcpy(o->line, line, len + 1);
    o->renderer = p->renderer;
    o->next = NULL;
    if (g_out_tail) g_out_tail->next = o;
    else g_out_head = o;
    g_out_tail = o;
}

static int
ns_aud_be32(const unsigned char *b, size_t n, size_t off, uint32_t *out)
{
    if (n < off + 4) return 0;
    *out = ((uint32_t)b[off] << 24) | ((uint32_t)b[off + 1] << 16) |
           ((uint32_t)b[off + 2] << 8) | (uint32_t)b[off + 3];
    return 1;
}

static size_t
ns_aud_ring_high(ns_player *p)
{
    return (size_t)(NS_AUD_HIGH_MS * p->rate / 1000);
}

static size_t
ns_aud_ring_prebuf(ns_player *p)
{
    return (size_t)(NS_AUD_PREBUF_MS * p->rate / 1000);
}

static size_t
ns_aud_ring_keep(ns_player *p)
{
    return (size_t)(NS_AUD_KEEP_MS * p->rate / 1000);
}

static void
ns_aud_ring_alloc(ns_player *p)
{
    size_t frames = (size_t)(NS_AUD_RING_MAX_MS * p->rate / 1000);
    free(p->ring);
    p->ring = malloc(frames * (size_t)p->channels * sizeof(float));
    p->ring_cap = p->ring ? frames : 0;
    p->ring_rd = 0;
    p->ring_fill = 0;
}

static void
ns_aud_ring_flush(ns_player *p)
{
    p->ring_rd = 0;
    p->ring_fill = 0;
    p->clock_set = 0;
}

static void
ns_aud_ring_push(ns_player *p, const float *pcm, size_t frames, double pts)
{
    if (!p->ring || !frames) return;
    size_t ch = (size_t)p->channels;
    if (p->ring_fill == 0) p->ring_head_pts = pts;
    for (size_t f = 0; f < frames; f++) {
        size_t at = (p->ring_rd + p->ring_fill) % p->ring_cap;
        for (int c = 0; c < p->channels; c++)
            p->ring[at * ch + (size_t)c] = pcm[f * ch + (size_t)c] * p->volume;
        p->ring_fill++;
        if (p->ring_fill >= p->ring_cap) {
            size_t keep = ns_aud_ring_keep(p);
            p->ring_rd = (p->ring_rd + p->ring_fill - keep) % p->ring_cap;
            p->ring_fill = keep;
            p->ring_head_pts = pts + (double)(f + 1) / (double)p->rate;
        }
    }
}

static void
ns_aud_stream_close(ns_player *p)
{
    if (!p->ao) return;
    AAudioStream_requestStop(p->ao);
    AAudioStream_close(p->ao);
    p->ao = NULL;
    p->started = 0;
    p->clock_set = 0;
}

static int
ns_aud_stream_open(ns_player *p)
{
    AAudioStreamBuilder *b = NULL;
    if (AAudio_createStreamBuilder(&b) != AAUDIO_OK) return 0;
    AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT);
    AAudioStreamBuilder_setSampleRate(b, (int32_t)p->rate);
    AAudioStreamBuilder_setChannelCount(b, (int32_t)p->channels);
    AAudioStreamBuilder_setPerformanceMode(
        b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStream *st = NULL;
    aaudio_result_t rc = AAudioStreamBuilder_openStream(b, &st);
    AAudioStreamBuilder_delete(b);
    if (rc != AAUDIO_OK || !st) {
        LOGW("aaudio open failed %s rc=%d", p->token, (int)rc);
        return 0;
    }
    AAudioStream_setBufferSizeInFrames(
        st, (int32_t)(NS_AUD_HIGH_MS * p->rate / 1000));
    p->ao = st;
    return 1;
}

static void
ns_aud_dec_free(ns_player *p)
{
    if (p->dec) {
        ns_os_adec_free(p->dec);
        p->dec = NULL;
    }
}

static void
ns_aud_frag_reset(ns_player *p)
{
    p->frag_pending = 0;
    p->frag_n = 0;
}

static void
ns_aud_stream_reset(ns_player *p)
{
    p->q_head = 0;
    p->q_len = 0;
    ns_aud_frag_reset(p);
    ns_aud_ring_flush(p);
    ns_aud_dec_free(p);
}

static void
ns_aud_free(ns_player *p)
{
    ns_aud_stream_close(p);
    ns_aud_dec_free(p);
    if (p->fd >= 0) close(p->fd);
    free(p->trun);
    free(p->queue);
    free(p->ring);
    free(p);
}

static void
ns_aud_drop(ns_player *p)
{
    ns_player **it = &g_players;
    while (*it && *it != p) it = &(*it)->next;
    if (*it) *it = p->next;
    fprintf(stderr, "DBG drop %s\n", p->token);
    ns_aud_free(p);
}

static void
ns_aud_reuse(ns_player *p, int fd, const char *path)
{
    if (p->fd >= 0) close(p->fd);
    p->fd = fd;
    snprintf(p->path, sizeof p->path, "%s", path);
    p->parse_pos = 0;
    p->post_moov_pos = 0;
    p->moov_done = 0;
    p->moov_failed = 0;
    p->asc_len = 0;
    p->timescale = 0;
    p->prev_frag_end = 0;
    ns_aud_stream_reset(p);
    p->seek_pending = 0;
    p->ended_reported = 0;
    p->dead = 0;
    fprintf(stderr, "DBG reuse fd=%d path=%s\n", fd, path);
}

static void
ns_aud_moov_walk(ns_player *p, const unsigned char *b, size_t n, size_t skip);

static void
ns_aud_moov_walk(ns_player *p, const unsigned char *b, size_t n, size_t skip)
{
    uint32_t ts;
    size_t i = skip;
    while (i + 8 <= n) {
        uint32_t size;
        if (!ns_aud_be32(b, n, i, &size) || size < 8 || i + size > n) break;
        const unsigned char *body = b + i + 8;
        size_t blen = size - 8;
        const unsigned char *t = b + i + 4;
        if (!memcmp(t, "trak", 4) || !memcmp(t, "mdia", 4) ||
            !memcmp(t, "minf", 4) || !memcmp(t, "stbl", 4))
            ns_aud_moov_walk(p, body, blen, 0);
        else if (!memcmp(t, "stsd", 4))
            ns_aud_moov_walk(p, body, blen, 8);
        else if (!memcmp(t, "mp4a", 4) || !memcmp(t, "enca", 4))
            ns_aud_moov_walk(p, body, blen, 28);
        else if (!memcmp(t, "mdhd", 4) && blen >= (size_t)(body[0] == 1 ? 24 : 16)) {
            size_t ts_off = body[0] == 1 ? 20 : 12;
            if (ns_aud_be32(body, blen, ts_off, &ts)) p->timescale = ts;
        } else if (!memcmp(t, "esds", 4) && blen > 4) {
            size_t d = 4;
            while (d + 2 <= blen && d < 256) {
                int tag = body[d++];
                int len = 0;
                for (int nb = 0; nb < 4 && d < blen; nb++) {
                    int x = body[d++];
                    len = (len << 7) | (x & 0x7f);
                    if (!(x & 0x80)) break;
                }
                if (tag == 0x05) {
                    int cp = len < (int)sizeof p->asc ? len : (int)sizeof p->asc;
                    if (cp > 0 && d + (size_t)cp <= blen) {
                        memcpy(p->asc, body + d, (size_t)cp);
                        p->asc_len = cp;
                    }
                    break;
                }
                if (tag == 0x03) d += 3;
                else if (tag == 0x04) d += 13;
                else break;
            }
        }
        i += size;
    }
}

static int
ns_aud_parse_moov(ns_player *p, const unsigned char *b, size_t n)
{
    p->timescale = 0;
    p->asc_len = 0;
    ns_aud_moov_walk(p, b, n, 8);
    if (!p->timescale || !p->asc_len) {
        if (!p->moov_failed) {
            p->moov_failed = 1;
            LOGW("moov incomplete %s ts=%u asc=%d", p->token, p->timescale,
                 p->asc_len);
        }
        return 0;
    }
    int cfg_rate = 0, cfg_ch = 0;
    if (ns_os_aac_config(p->asc, (size_t)p->asc_len, &cfg_rate, &cfg_ch,
                         NULL) != 1 || cfg_rate <= 0 || cfg_ch <= 0) {
        LOGW("aac config failed %s", p->token);
        return 0;
    }
    p->rate = cfg_rate;
    p->channels = cfg_ch;
    p->moov_done = 1;
    ns_aud_ring_alloc(p);
    LOGW("audio stream ready %s rate=%d ch=%d", p->token, cfg_rate, cfg_ch);
    return 1;
}

void
ns_aud_queue(ns_player *p, off_t off, int size, double pts)
{
    if (p->q_len == p->q_cap) {
        int ncap = p->q_cap ? p->q_cap * 2 : 256;
        ns_sample *g = realloc(p->queue, (size_t)ncap * sizeof(ns_sample));
        if (!g) return;
        p->queue = g;
        p->q_cap = ncap;
    }
    if (p->q_head == p->q_cap) {
        memmove(p->queue, p->queue + p->q_head,
                (size_t)p->q_len * sizeof(ns_sample));
        p->q_head = 0;
    }
    ns_sample *s = p->queue + p->q_head + p->q_len;
    s->off = off;
    s->size = size;
    s->pts = pts;
    p->q_len++;
}

static void
ns_aud_traf_walk(ns_player *p, const unsigned char *b, size_t n)
{
    size_t i = 0;
    while (i + 8 <= n) {
        uint32_t size;
        if (!ns_aud_be32(b, n, i, &size) || size < 8 || i + size > n) break;
        const unsigned char *body = b + i + 8;
        size_t blen = size - 8;
        const unsigned char *t = b + i + 4;
        if (!memcmp(t, "tfhd", 4) && blen >= 8) {
            ns_aud_be32(body, blen, 0, &p->tfhd_flags);
            if (p->tfhd_flags & 0x000001) {
                uint32_t hi, lo;
                if (ns_aud_be32(body, blen, 8, &hi) &&
                    ns_aud_be32(body, blen, 12, &lo))
                    p->tfhd_base = (off_t)(((uint64_t)hi << 32) | lo);
            }
        } else if (!memcmp(t, "tfdt", 4) && blen >= 8) {
            uint32_t lo;
            if (body[0] == 1 && blen >= 12) {
                uint32_t hi;
                ns_aud_be32(body, blen, 4, &hi);
                ns_aud_be32(body, blen, 8, &lo);
                p->frag_base_units = (long long)(((uint64_t)hi << 32) | lo);
            } else {
                ns_aud_be32(body, blen, 4, &lo);
                p->frag_base_units = (long long)lo;
            }
            p->have_base_time = 1;
        } else if (!memcmp(t, "trun", 4) && blen >= 8) {
            uint32_t rflags;
            ns_aud_be32(body, blen, 0, &rflags);
            uint32_t count;
            ns_aud_be32(body, blen, 4, &count);
            size_t d = 8;
            int32_t off = -1;
            if (rflags & 0x000001) {
                uint32_t v;
                if (!ns_aud_be32(body, blen, d, &v)) return;
                off = (int32_t)v;
                d += 4;
            }
            if (rflags & 0x000004) d += 4;
            if (count > 100000) return;
            ns_frag_sample *fs = malloc((size_t)count * sizeof *fs);
            if (!fs) return;
            for (uint32_t s = 0; s < count; s++) {
                fs[s].dur = 1024;
                fs[s].size = 0;
                if (rflags & 0x000100) {
                    if (!ns_aud_be32(body, blen, d, &fs[s].dur)) {
                        free(fs);
                        return;
                    }
                    d += 4;
                }
                if (rflags & 0x000200) {
                    if (!ns_aud_be32(body, blen, d, &fs[s].size)) {
                        free(fs);
                        return;
                    }
                    d += 4;
                }
                if (rflags & 0x000400) d += 4;
                if (rflags & 0x000800) d += 4;
            }
            free(p->trun);
            p->trun = fs;
            p->frag_n = (int)count;
            if (off >= 0) p->frag_data_off = off;
        }
        i += size;
    }
}

static int
ns_aud_parse_moof(ns_player *p, const unsigned char *b, size_t n,
                  off_t moof_start)
{
    p->tfhd_flags = 0;
    p->tfhd_base = 0;
    p->frag_base_units = 0;
    p->have_base_time = 0;
    p->frag_data_off = -1;
    p->frag_n = 0;
    size_t i = 8;
    while (i + 8 <= n) {
        uint32_t size;
        if (!ns_aud_be32(b, n, i, &size) || size < 8 || i + size > n) break;
        const unsigned char *body = b + i + 8;
        size_t blen = size - 8;
        const unsigned char *t = b + i + 4;
        if (!memcmp(t, "traf", 4))
            ns_aud_traf_walk(p, body, blen);
        i += size;
    }
    fprintf(stderr, "DBG moof done n=%d base=%d off=%d flags=%x\n",
            p->frag_n, p->have_base_time, p->frag_data_off, p->tfhd_flags);
    if (!p->frag_n || !p->have_base_time || p->frag_data_off < 0) return 0;
    if (p->tfhd_flags & 0x020000)
        p->tfhd_base = moof_start;
    else if (!(p->tfhd_flags & 0x000001)) {
        if (p->prev_frag_end <= 0) return 0;
        p->tfhd_base = p->prev_frag_end;
    }
    p->frag_total_dur = 0;
    p->frag_total_size = 0;
    for (int s = 0; s < p->frag_n; s++) {
        p->frag_total_dur += p->trun[s].dur;
        p->frag_total_size += p->trun[s].size;
    }
    p->frag_moof_start = moof_start;
    p->frag_pending = 1;
    return 1;
}

static void
ns_aud_parse_boxes(ns_player *p)
{
    struct stat st;
    if (fstat(p->fd, &st) != 0) return;
    for (;;) {
        if (p->frag_pending) {
            off_t need = p->frag_moof_start + (off_t)p->frag_data_off +
                         (off_t)p->frag_total_size;
            if (need > st.st_size) return;
            double frag_end = (double)(p->frag_base_units +
                                       (long long)p->frag_total_dur) /
                              (double)p->timescale;
            p->prev_frag_end = p->frag_moof_start + (off_t)p->frag_data_off +
                               (off_t)p->frag_total_size;
            fprintf(stderr, "FRAG base=%lld end=%.3f seek=%d target=%.3f n=%d\n",
                    p->frag_base_units, frag_end, p->seek_pending,
                    p->seek_target, p->frag_n);
            if (p->seek_pending && frag_end <= p->seek_target) {
                ns_aud_frag_reset(p);
                continue;
            }
            off_t off = p->frag_moof_start + (off_t)p->frag_data_off;
            int queued = 0;
            double cum = 0;
            for (int s = 0; s < p->frag_n; s++) {
                double pts = (double)(p->frag_base_units +
                                      (long long)(cum * (double)p->timescale)) /
                             (double)p->timescale;
                fprintf(stderr, "SMP s=%d pts=%.4f q=%d\n", s, pts,
                        !p->seek_pending || pts >= p->seek_target - 0.02);
                if (!p->seek_pending || pts >= p->seek_target - 0.02) {
                    ns_aud_queue(p, off, (int)p->trun[s].size, pts);
                    queued = 1;
                }
                off += (off_t)p->trun[s].size;
                cum += (double)p->trun[s].dur / (double)p->timescale;
            }
            if (p->seek_pending && queued) {
                p->seek_pending = 0;
                p->clock_set = 0;
            }
            ns_aud_frag_reset(p);
            continue;
        }
        unsigned char hdr[16];
        if (p->parse_pos + 8 > st.st_size) return;
        if (pread(p->fd, hdr, 16, p->parse_pos) < 8) return;
        uint32_t size = ((uint32_t)hdr[0] << 24) | ((uint32_t)hdr[1] << 16) |
                        ((uint32_t)hdr[2] << 8) | (uint32_t)hdr[3];
        off_t box_size;
        size_t hdr_len = 8;
        if (size == 1) {
            if (p->parse_pos + 16 > st.st_size) return;
            uint32_t hi = ((uint32_t)hdr[8] << 24) | ((uint32_t)hdr[9] << 16) |
                          ((uint32_t)hdr[10] << 8) | (uint32_t)hdr[11];
            uint32_t lo = ((uint32_t)hdr[12] << 24) | ((uint32_t)hdr[13] << 16) |
                          ((uint32_t)hdr[14] << 8) | (uint32_t)hdr[15];
            box_size = (off_t)(((uint64_t)hi << 32) | lo);
            hdr_len = 16;
        } else if (size == 0) {
            box_size = st.st_size - p->parse_pos;
        } else {
            box_size = (off_t)size;
        }
        if (box_size < (off_t)hdr_len ||
            p->parse_pos + box_size > st.st_size) return;
        const char *type = (const char *)hdr + 4;
        if (!memcmp(type, "moov", 4)) {
            size_t n = (size_t)box_size < NS_AUD_MOOV_MAX
                       ? (size_t)box_size : NS_AUD_MOOV_MAX;
            unsigned char *b = malloc(n);
            if (!b) return;
            ssize_t got = pread(p->fd, b, n, p->parse_pos);
            if (got == (ssize_t)n) {
                ns_aud_parse_moov(p, b, n);
                p->post_moov_pos = p->parse_pos + box_size;
            }
            free(b);
            if (!p->moov_done) return;
        } else if (!memcmp(type, "moof", 4) && box_size <= NS_AUD_MOOV_MAX) {
            unsigned char *b = malloc((size_t)box_size);
            if (!b) return;
            ssize_t got = pread(p->fd, b, (size_t)box_size, p->parse_pos);
            if (got == (ssize_t)box_size)
                ns_aud_parse_moof(p, b, (size_t)box_size, p->parse_pos);
            free(b);
        }
        p->parse_pos += box_size;
    }
}

static int
ns_aud_decode_next(ns_player *p)
{
    fprintf(stderr, "DBG decode q=%d cap=%zu\n", p->q_len, p->ring_cap);
    if (!p->dec) {
        p->dec = ns_os_adec_new_aac(p->asc, (size_t)p->asc_len, p->rate,
                                    p->channels);
        if (!p->dec) {
            LOGW("aac decoder open failed %s", p->token);
            return -1;
        }
    }
    if (!p->q_len) return 0;
    ns_sample *s = p->queue + p->q_head;
    if (s->size <= 0 || s->size > 65536) {
        p->q_head++;
        p->q_len--;
        return 1;
    }
    unsigned char buf[65536];
    if (pread(p->fd, buf, (size_t)s->size, s->off) != s->size) return 0;
    float *pcm = NULL;
    size_t frames = 0;
    int out_rate = 0, out_ch = 0;
    int ok = ns_os_adec_decode(p->dec, buf, (size_t)s->size, &pcm, &frames,
                               &out_rate, &out_ch);
    p->q_head++;
    p->q_len--;
    if (!ok) return 1;
    if (out_rate > 0 && out_ch > 0 &&
        (out_rate != p->rate || out_ch != p->channels)) {
        p->rate = out_rate;
        p->channels = out_ch;
        ns_aud_stream_close(p);
        ns_aud_ring_alloc(p);
    }
    double pts = s->pts;
    if (!p->ring_cap || p->ring_cap < frames)
        ns_aud_ring_alloc(p);
    ns_aud_ring_push(p, pcm, frames, pts);
    free(pcm);
    return 1;
}

static double
ns_aud_pos(ns_player *p)
{
    if (p->seek_pending) return p->seek_target;
    if (!p->ao || !p->clock_set) return p->timeline_offset;
    int64_t frames = 0;
    int64_t nanos = 0;
    double dev_frames;
    if (AAudioStream_getTimestamp(p->ao, CLOCK_MONOTONIC, &frames,
                                  &nanos) == AAUDIO_OK && frames >= 0) {
        double now = ns_aud_now_ms();
        double then = (double)nanos / 1e6;
        dev_frames = (double)frames +
                     (now > then ? (now - then) * (double)p->rate / 1000.0
                                 : 0.0);
    } else {
        dev_frames = (double)AAudioStream_getFramesWritten(p->ao);
    }
    double pos = p->clock_media + (dev_frames - (double)p->clock_frame) /
                 (double)p->rate;
    return pos < p->timeline_offset ? p->timeline_offset : pos;
}

static void
ns_aud_write_ring(ns_player *p)
{
    if (!p->ao) return;
    size_t ch = (size_t)p->channels;
    while (p->ring_fill > 0 && p->started) {
        size_t contig = p->ring_cap - p->ring_rd;
        if (contig > p->ring_fill) contig = p->ring_fill;
        if (!p->clock_set) {
            p->clock_media = p->ring_head_pts;
            p->clock_frame = AAudioStream_getFramesWritten(p->ao);
            p->clock_set = 1;
        }
        int32_t wrote = AAudioStream_write(p->ao, p->ring + p->ring_rd * ch,
                                           (int32_t)contig, 30000000L);
        if (wrote <= 0) break;
        p->ring_rd = (p->ring_rd + (size_t)wrote) % p->ring_cap;
        p->ring_fill -= (size_t)wrote;
        p->ring_head_pts += (double)wrote / (double)p->rate;
    }
}

static void
ns_aud_pump(ns_player *p, double now)
{
    fprintf(stderr, "PUMP fd=%d moov=%d dead=%d q=%d seek=%d\n", p->fd,
            p->moov_done, p->dead, p->q_len, p->seek_pending);
    if (p->fd < 0) return;
    ns_aud_parse_boxes(p);
    fprintf(stderr, "DBG pump moov=%d fragpend=%d q=%d ring=%zu cap=%zu pos=%ld\n",
            p->moov_done, p->frag_pending, p->q_len, p->ring_fill, p->ring_cap,
            (long)p->parse_pos);
    if (!p->moov_done) return;
    while (p->ring_cap && p->ring_fill < ns_aud_ring_high(p) &&
           ns_aud_decode_next(p) > 0) {
    }
    if (!p->ao && p->playing && !p->seek_pending &&
        p->ring_fill >= ns_aud_ring_prebuf(p) && ns_aud_stream_open(p)) {
        AAudioStream_requestStart(p->ao);
        p->started = 1;
    }
    if (p->ao && p->ring_fill > 0) {
        if (p->playing && !p->started) {
            AAudioStream_requestStart(p->ao);
            p->started = 1;
        }
        if (!p->playing && p->started) {
            AAudioStream_requestPause(p->ao);
            p->started = 0;
            p->clock_set = 0;
        }
        if (p->started) ns_aud_write_ring(p);
    }
    struct stat st;
    int at_eof = fstat(p->fd, &st) == 0 &&
                 p->parse_pos >= st.st_size && !p->frag_pending &&
                 p->q_len == 0 && p->ring_fill == 0;
    if (at_eof && !p->incomplete && !p->seek_pending) {
        if (p->loop) {
            p->parse_pos = p->post_moov_pos ? p->post_moov_pos : 0;
            p->ended_reported = 0;
            ns_aud_ring_flush(p);
            ns_aud_dec_free(p);
        } else if (!p->ended_reported) {
            p->ended_reported = 1;
            p->playing = 0;
            ns_aud_feedback(p, "ended %s", p->token);
        }
    }
    fprintf(stderr, "PUMP2 ring=%zu q=%d ao=%d clock=%d started=%d\n",
            p->ring_fill, p->q_len, !!p->ao, p->clock_set, p->started);
    double pos = ns_aud_pos(p);
    fprintf(stderr, "DBG pos clock=%d media=%.3f frame=%lld dev=%lld ao=%d play=%d eof=%d\n",
            p->clock_set, p->clock_media, p->clock_frame,
            p->ao ? AAudioStream_getFramesWritten(p->ao) : -1LL, !!p->ao,
            p->playing, 0);
    fprintf(stderr, "DBG gate play=%d gap=%.0f now=%.0f last=%.0f\n",
            p->playing, now - p->last_pos_wall, now, p->last_pos_wall);
    if (p->playing && now - p->last_pos_wall >= (double)NS_AUD_POS_MS) {
        p->last_pos_wall = now;
        fprintf(stderr, "DBG fire pos=%.3f serial=%u wall=%.0f\n", pos,
                p->seek_serial, now);
        ns_aud_feedback(p, "pos %s %.3f %u", p->token, pos, p->seek_serial);
    }
}

static void
ns_aud_apply(ns_player *p, char *op, char *rest)
{
    if (!strcmp(op, "play") || !strcmp(op, "resume")) {
        p->playing = 1;
        return;
    }
    if (!strcmp(op, "pause")) {
        p->playing = 0;
        ns_aud_feedback(p, "paused %s", p->token);
        return;
    }
    if (!strcmp(op, "stop")) {
        fprintf(stderr, "DBG stop cmd for %s\n", p->token);
        p->dead = 1;
        return;
    }
    if (!strcmp(op, "seek")) {
        char *save = NULL;
        char *sec = rest ? strtok_r(rest, " ", &save) : NULL;
        if (!sec) return;
        char *ser = strtok_r(NULL, " ", &save);
        p->seek_target = atof(sec);
        if (ser) p->seek_serial = (unsigned)strtoul(ser, NULL, 10);
        p->seek_pending = 1;
        p->ended_reported = 0;
        p->parse_pos = p->post_moov_pos ? p->post_moov_pos : 0;
        ns_aud_frag_reset(p);
        p->q_head = 0;
        p->q_len = 0;
        ns_aud_ring_flush(p);
        ns_aud_dec_free(p);
        return;
    }
    if (!strcmp(op, "complete")) {
        p->incomplete = !(rest && atoi(rest) != 0);
        return;
    }
    if (!strcmp(op, "offset")) {
        p->timeline_offset = rest && atof(rest) > 0.0 ? atof(rest) : 0.0;
        return;
    }
    if (!strcmp(op, "volume")) {
        float v = rest ? (float)atof(rest) : 1.0f;
        if (!(v > 0)) v = 0;
        if (v > 1) v = 1;
        p->volume = v;
        return;
    }
    if (!strcmp(op, "loop")) {
        p->loop = rest && atoi(rest) != 0;
        return;
    }
    if (!strcmp(op, "reload")) {
        char *url = rest;
        while (url && *url == ' ') url++;
        if (!url || !*url) return;
        char path[4096];
        snprintf(path, sizeof path, "%s", url);
        if (!strncmp(path, "file://", 7))
            memmove(path, path + 7, strlen(path + 7) + 1);
        fprintf(stderr, "DBG apply reload path=%s\n", path);
        int fd = open(path, O_RDONLY);
        if (fd < 0) {
            LOGW("reload open %s failed: %s", path, strerror(errno));
            return;
        }
        ns_aud_reuse(p, fd, path);
        return;
    }
}

static ns_player *
ns_aud_find(const char *token)
{
    for (ns_player *p = g_players; p; p = p->next)
        if (!strcmp(p->token, token)) return p;
    return NULL;
}

static void
ns_aud_open(void *page, void *renderer, char *token, char *url)
{
    while (*url == ' ') url++;
    char path[4096];
    snprintf(path, sizeof path, "%s", url);
    if (!strncmp(path, "file://", 7))
        memmove(path, path + 7, strlen(path + 7) + 1);
    int fd = open(path, O_RDONLY);
    if (fd < 0) {
        LOGW("audio open %s failed: %s", path, strerror(errno));
        return;
    }
    ns_player *p = ns_aud_find(token);
    if (p) {
        ns_aud_reuse(p, fd, path);
        return;
    }
    int count = 0;
    for (ns_player *q = g_players; q; q = q->next) count++;
    if (count >= NS_AUD_OPEN_MAX) {
        close(fd);
        return;
    }
    p = calloc(1, sizeof *p);
    if (!p) {
        close(fd);
        return;
    }
    snprintf(p->token, sizeof p->token, "%s", token);
    snprintf(p->path, sizeof p->path, "%s", path);
    p->page = page;
    p->renderer = renderer;
    p->fd = fd;
    p->volume = 1.0f;
    p->incomplete = 1;
    p->next = g_players;
    g_players = p;}

static void
ns_aud_exec(void *page, void *renderer, char *line)
{
    fprintf(stderr, "DBG exec: %s\n", line);
    char *sp = strchr(line, ' ');
    if (!sp) return;
    *sp++ = '\0';
    if (!strcmp(line, "open") || !strcmp(line, "reload")) {
        char *token = sp;
        char *url = strchr(token, ' ');
        if (!url) return;
        *url++ = '\0';
        if (!strcmp(line, "reload")) {
            ns_player *p = ns_aud_find(token);
            if (p) {
                ns_aud_apply(p, "reload", url);
                return;
            }
        }
        ns_aud_open(page, renderer, token, url);
        return;
    }
    char *token = sp;
    char *rest = strchr(token, ' ');
    if (rest) *rest++ = '\0';
    ns_player *p = ns_aud_find(token);
    if (p) ns_aud_apply(p, line, rest);
}

static void *
ns_aud_worker(void *unused)
{
    (void)unused;
    for (;;) {
        double t0 = ns_aud_now_ms();
        pthread_mutex_lock(&g_lock);
        while (g_cmd_head) {
            struct ns_cmd *c = g_cmd_head;
            g_cmd_head = c->next;
            if (!g_cmd_head) g_cmd_tail = NULL;
            ns_aud_exec(c->page, c->renderer, c->line);
            free(c);
        }
        for (ns_player *p = g_players; p;) {
            ns_player *next = p->next;
            if (p->dead) ns_aud_drop(p);
            else ns_aud_pump(p, t0);
            p = next;
        }
        struct ns_out *out = g_out_head;
        g_out_head = g_out_tail = NULL;
        pthread_mutex_unlock(&g_lock);
        fprintf(stderr, "DBG tick held=%.1fms players=%s\n", ns_aud_now_ms() - t0,
                g_players ? "yes" : "NONE");
        for (ns_player *q = g_players; q; q = q->next)
            fprintf(stderr, "DBG player %s fd=%d moov=%d fail=%d dead=%d playing=%d\n",
                    q->token, q->fd, q->moov_done, q->moov_failed, q->dead,
                    q->playing);
        while (out) {
            struct ns_out *o = out;
            out = o->next;
            if (g_feedback) g_feedback(o->renderer, o->line);
            free(o);
        }
        struct timespec ts = { 0, NS_AUD_POLL_MS * 1000000L };
        nanosleep(&ts, NULL);
    }
    return NULL;
}

void
ns_audio_command(void *page, void *renderer, const char *line)
{
    if (!line || !*line) return;
    size_t len = strlen(line);
    struct ns_cmd *c = malloc(sizeof *c + len + 1);
    if (!c) return;
    memcpy(c->line, line, len + 1);
    c->page = page;
    c->renderer = renderer;
    c->next = NULL;
    pthread_mutex_lock(&g_lock);
    if (g_cmd_tail) g_cmd_tail->next = c;
    else g_cmd_head = c;
    g_cmd_tail = c;
    if (!g_worker_running) {
        g_worker_running = 1;
        if (pthread_create(&g_worker, NULL, ns_aud_worker, NULL) == 0)
            pthread_detach(g_worker);
        else
            g_worker_running = 0;
    }
    pthread_mutex_unlock(&g_lock);
}

void
ns_audio_page_closed(void *page)
{
    pthread_mutex_lock(&g_lock);
    while (g_cmd_head) {
        struct ns_cmd *c = g_cmd_head;
        g_cmd_head = c->next;
        if (!g_cmd_head) g_cmd_tail = NULL;
        if (c->page == page) free(c);
        else ns_aud_exec(c->page, c->renderer, c->line);
    }
    for (ns_player *p = g_players; p;) {
        ns_player *next = p->next;
        if (p->page == page) ns_aud_drop(p);
        p = next;
    }
    pthread_mutex_unlock(&g_lock);
}
