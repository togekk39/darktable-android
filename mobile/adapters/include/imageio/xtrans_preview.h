/* SPDX-License-Identifier: GPL-3.0-or-later */
#pragma once

#include "common/darktable.h"
#include "common/math.h"
#include "develop/format.h"
#include "develop/pixelpipe.h"
#include "develop/pixelpipe_cache.h"

enum { DT_MOBILE_XTRANS_CHUNKS = 16 };

/* borrow the other export cache line only when the input and descriptor
 * belong to the active line. Each band starts at a cache-line boundary */
static inline int dt_mobile_xtrans_export_rows(const dt_dev_pixelpipe_cache_t *cache,
                                              const void *input,
                                              const dt_iop_buffer_dsc_t *format,
                                              const dt_iop_roi_t *roi)
{
  if(cache->entries != DT_PIPECACHE_MIN || !input || roi->width < 1 || roi->height < 1)
    return 0;
  const int active = cache->calls & 1;
  const int other = active ^ 1;
  if(cache->data[active] != input || &cache->dsc[active] != format
     || !cache->data[other] || cache->data[other] == input)
    return 0;
  const size_t stride = (size_t)roi->width * sizeof(dt_aligned_pixel_t);
  if((size_t)roi->height > cache->size[active] / stride) return 0;
  const size_t bytes = MIN(cache->size[other], 32 * DT_MEGA);
  const int rows = (bytes / stride) & ~15;
  return rows < roi->height ? rows : 0;
}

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
  gboolean from_sensor;
  uint8_t source[32];
  dt_iop_buffer_dsc_t descriptor;
} dt_mobile_xtrans_cache_t;

static inline size_t dt_mobile_xtrans_bytes(const dt_iop_roi_t *roi)
{
  const size_t stride = 4 * sizeof(float);
  if(roi->width <= 0 || roi->height <= 0
     || (size_t)roi->width > 64 * DT_MEGA / stride / roi->height)
    return 0;
  return (size_t)roi->width * roi->height * stride;
}

/* fixed chunks make the digest independent of the OpenMP worker count */
static inline void dt_mobile_xtrans_hash_bytes(uint8_t digest[DT_MOBILE_XTRANS_CHUNKS][32],
                                              const void *input, const size_t bytes)
{
  const size_t chunk = bytes / DT_MOBILE_XTRANS_CHUNKS;
  DT_OMP_FOR()
  for(int k = 0; k < DT_MOBILE_XTRANS_CHUNKS; k++)
  {
    const size_t start = chunk * k;
    const size_t end = k == DT_MOBILE_XTRANS_CHUNKS - 1 ? bytes : start + chunk;
    GChecksum *sum = g_checksum_new(G_CHECKSUM_SHA256);
    g_checksum_update(sum, (const guchar *)input + start, end - start);
    gsize len = sizeof(digest[k]);
    g_checksum_get_digest(sum, digest[k], &len);
    g_checksum_free(sum);
  }
}

static inline void dt_mobile_xtrans_digest(dt_mobile_xtrans_key_t *key, const void *input)
{
  const size_t bytes = (size_t)key->input.width * key->input.height * sizeof(float);
  dt_mobile_xtrans_hash_bytes(key->digest, input, bytes);
}

/* never carry pixels across a switch between the sensor and float keys */
static inline gboolean dt_mobile_xtrans_select(dt_mobile_xtrans_cache_t *cache,
                                              const uint8_t *source,
                                              const dt_iop_roi_t *input,
                                              const dt_iop_roi_t *output)
{
  if(source && cache->from_sensor && cache->pixels
     && !memcmp(cache->source, source, sizeof(cache->source))
     && !memcmp(&cache->key.input, input, sizeof(*input))
     && !memcmp(&cache->key.output, output, sizeof(*output)))
    return TRUE;

  if(source || cache->from_sensor) g_clear_pointer(&cache->pixels, g_free);
  cache->from_sensor = source != NULL;
  if(source) memcpy(cache->source, source, sizeof(cache->source));
  return FALSE;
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
