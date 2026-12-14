/* Nordstjernen — decoded-image texture abstraction.
 * Copyright 2026 Andreas Røsdal
 * SPDX-License-Identifier: LicenseRef-NSL-1.0 OR GPL-3.0-or-later
 */

#include "texture.h"

#include <string.h>

struct ns_texture {
    gint           ref_count;
    int            width;
    int            height;
    gsize          stride;
    guchar        *bgra;
    void          *user_data;
    GDestroyNotify user_data_destroy;
};

ns_texture *
ns_texture_new(int width, int height, ns_texture_format format,
               GBytes *bytes, gsize stride)
{
    (void)format;
    if (width <= 0 || height <= 0 || !bytes) return NULL;

    gsize src_len = 0;
    const guchar *src = g_bytes_get_data(bytes, &src_len);
    if (stride > G_MAXSIZE / (gsize)height) return NULL;
    gsize needed = stride * (gsize)height;
    if (!src || src_len < needed) return NULL;

    ns_texture *t = g_new0(ns_texture, 1);
    t->ref_count = 1;
    t->width = width;
    t->height = height;
    t->stride = stride;
    t->bgra = g_malloc(needed);
    memcpy(t->bgra, src, needed);
    return t;
}

ns_texture *
ns_texture_ref(ns_texture *texture)
{
    if (texture) g_atomic_int_inc(&texture->ref_count);
    return texture;
}

void
ns_texture_unref(ns_texture *texture)
{
    if (texture && g_atomic_int_dec_and_test(&texture->ref_count)) {
        if (texture->user_data_destroy && texture->user_data)
            texture->user_data_destroy(texture->user_data);
        g_free(texture->bgra);
        g_free(texture);
    }
}

void
ns_texture_clear(ns_texture **texture)
{
    if (texture && *texture) {
        ns_texture_unref(*texture);
        *texture = NULL;
    }
}

int
ns_texture_get_width(ns_texture *texture)
{
    return texture ? texture->width : 0;
}

int
ns_texture_get_height(ns_texture *texture)
{
    return texture ? texture->height : 0;
}

void
ns_texture_download(ns_texture *texture, guchar *dst, gsize dst_stride)
{
    if (!texture || !dst) return;
    gsize row = (gsize)texture->width * 4;
    if (row > dst_stride) row = dst_stride;
    if (row > texture->stride) row = texture->stride;
    for (int y = 0; y < texture->height; y++)
        memcpy(dst + (gsize)y * dst_stride,
               texture->bgra + (gsize)y * texture->stride, row);
}

void
ns_texture_download_scaled(ns_texture *texture, guchar *dst, gsize dst_stride,
                           int dst_w, int dst_h)
{
    if (!texture || !dst || dst_w <= 0 || dst_h <= 0) return;
    int sw = texture->width, sh = texture->height;
    if (dst_w == sw && dst_h == sh) {
        ns_texture_download(texture, dst, dst_stride);
        return;
    }
    for (int y = 0; y < dst_h; y++) {
        double sy = ((double)y + 0.5) * sh / (double)dst_h - 0.5;
        if (sy < 0) sy = 0;
        int y0 = (int)sy;
        if (y0 > sh - 1) y0 = sh - 1;
        if (y0 < 0) y0 = 0;
        int y1 = y0 + 1 < sh ? y0 + 1 : y0;
        double fy = y1 == y0 ? 0.0 : sy - (double)y0;
        const guchar *r0 = texture->bgra + (size_t)y0 * texture->stride;
        const guchar *r1 = texture->bgra + (size_t)y1 * texture->stride;
        guchar *out = dst + (size_t)y * dst_stride;
        int y1f = (int)(fy * 256.0);
        for (int x = 0; x < dst_w; x++) {
            double sx = ((double)x + 0.5) * sw / (double)dst_w - 0.5;
            if (sx < 0) sx = 0;
            int x0 = (int)sx;
            if (x0 > sw - 1) x0 = sw - 1;
            if (x0 < 0) x0 = 0;
            int x1 = x0 + 1 < sw ? x0 + 1 : x0;
            double fx = x1 == x0 ? 0.0 : sx - (double)x0;
            int xf = (int)(fx * 256.0);
            const guchar *p00 = r0 + (size_t)x0 * 4;
            const guchar *p01 = r0 + (size_t)x1 * 4;
            const guchar *p10 = r1 + (size_t)x0 * 4;
            const guchar *p11 = r1 + (size_t)x1 * 4;
            guchar *o = out + (size_t)x * 4;
            for (int c = 0; c < 4; c++) {
                int top = p00[c] + ((((int)p01[c] - (int)p00[c]) * xf + 128)
                                    >> 8);
                int bot = p10[c] + ((((int)p11[c] - (int)p10[c]) * xf + 128)
                                    >> 8);
                o[c] = (guchar)(top + (((bot - top) * y1f + 128) >> 8));
            }
        }
    }
}

void *
ns_texture_get_user_data(ns_texture *texture)
{
    return texture ? texture->user_data : NULL;
}

void
ns_texture_set_user_data(ns_texture *texture, void *data,
                         GDestroyNotify destroy)
{
    if (!texture) {
        if (destroy && data) destroy(data);
        return;
    }
    if (texture->user_data_destroy && texture->user_data &&
        texture->user_data != data)
        texture->user_data_destroy(texture->user_data);
    texture->user_data = data;
    texture->user_data_destroy = destroy;
}
