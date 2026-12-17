/* SPDX-License-Identifier: GPL-3.0-or-later */
#pragma once

#include "common/darktable.h"
#include "common/math.h"
#include "develop/pixelpipe.h"

enum { DT_MOBILE_XTRANS_CHUNKS = 16 };

typedef struct dt_mobile_xtrans_key_t
{
  dt_iop_roi_t input, output;
  int method, smoothing, tile_height, overlap;
  uint8_t pattern[6][6];
  uint8_t digest[DT_MOBILE_XTRANS_CHUNKS][32];
} dt_mobile_xtrans_key_t;

gboolean dt_mobile_resample_xtrans_rows(const dt_mobile_xtrans_key_t *key,
                                       float *out, const float *in,
                                       int first_row, int past_row,
                                       int dst_first, int dst_past);

/* each preview builds a new pipe, so the session owns the scaled buffer */
typedef struct dt_mobile_xtrans_cache_t
{
  dt_mobile_xtrans_key_t key;
  void *pixels;
} dt_mobile_xtrans_cache_t;

static inline size_t dt_mobile_xtrans_bytes(const dt_iop_roi_t *roi)
{
  const size_t stride = 4 * sizeof(float);
  if(roi->width <= 0 || roi->height <= 0
     || (size_t)roi->width > 64 * DT_MEGA / stride / roi->height)
    return 0;
  return (size_t)roi->width * roi->height * stride;
}

/* hash the actual single-channel input, including any edits before demosaic.
 * Fixed chunks make the key independent of the OpenMP worker count */
static inline void dt_mobile_xtrans_digest(dt_mobile_xtrans_key_t *key, const void *input)
{
  const size_t bytes = (size_t)key->input.width * key->input.height * sizeof(float);
  const size_t chunk = bytes / DT_MOBILE_XTRANS_CHUNKS;
  DT_OMP_FOR()
  for(int k = 0; k < DT_MOBILE_XTRANS_CHUNKS; k++)
  {
    const size_t start = chunk * k;
    const size_t end = k == DT_MOBILE_XTRANS_CHUNKS - 1 ? bytes : start + chunk;
    GChecksum *sum = g_checksum_new(G_CHECKSUM_SHA256);
    g_checksum_update(sum, (const guchar *)input + start, end - start);
    gsize len = sizeof(key->digest[k]);
    g_checksum_get_digest(sum, key->digest[k], &len);
    g_checksum_free(sum);
  }
}

static inline gboolean dt_mobile_xtrans_restore(dt_mobile_xtrans_cache_t *cache,
                                                const dt_mobile_xtrans_key_t *key, void *output)
{
  if(!cache->pixels) return FALSE;
  const size_t bytes = dt_mobile_xtrans_bytes(&key->output);
  if(!bytes || memcmp(&cache->key, key, sizeof(*key)))
  {
    g_clear_pointer(&cache->pixels, g_free);
    return FALSE;
  }
  memcpy(output, cache->pixels, bytes);
  return TRUE;
}

static inline void dt_mobile_xtrans_store(dt_mobile_xtrans_cache_t *cache,
                                         const dt_mobile_xtrans_key_t *key, const void *output)
{
  const size_t bytes = dt_mobile_xtrans_bytes(&key->output);
  g_clear_pointer(&cache->pixels, g_free);
  if(!bytes) return;
  cache->pixels = g_try_malloc(bytes);
  if(!cache->pixels) return;
  cache->key = *key;
  memcpy(cache->pixels, output, bytes);
}
