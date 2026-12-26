/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifdef __linux__
#include <sys/mman.h>
#include <unistd.h>
#endif

static void _mobile_store_preview(dt_mobile_xtrans_cache_t *cache, const dt_mobile_xtrans_key_t *key,
                                  const float *out)
{
  dt_mobile_module_timing_t *parts = dt_mobile_module_timing();
  const gint64 start = parts ? g_get_monotonic_time() : 0;
  dt_mobile_xtrans_store(cache, key, out);
  if(parts) parts->store_us += g_get_monotonic_time() - start;
}

// only the single-use export cache owns this input. Keep the tile grid
// and its mirrored borders intact while releasing consumed sensor rows
static gboolean _mobile_xtrans_direct(dt_dev_pixelpipe_iop_t *piece, float *in, float *out,
                                      const int width, const int height, const uint8_t (*xtrans)[6],
                                      const uint32_t filters, const int passes,
                                      const int tile_rows, const int overlap)
{
#ifdef MADV_DONTNEED
  dt_dev_pixelpipe_t *pipe = piece->pipe;
  dt_dev_pixelpipe_cache_t *cache = &pipe->cache;
  const dt_develop_blend_params_t *blend = piece->blendop_data;
  const int current = cache->calls & 1;
  const int other = current ^ 1;
  const int pad = passes == 1 ? 12 : 17;
  const int rows = tile_rows ? tile_rows : 6 * (DT_MARKESTEIJN_TS - 2 * pad);
  const size_t stride = (size_t)width * sizeof(float);
  if(!pipe->mobile_raw_export || height <= rows || width < DT_MARKESTEIJN_TS
     || rows <= 2 * pad + 2 || overlap > rows || overlap < 0
     || pipe->devid != DT_DEVICE_CPU || pipe->store_all_raster_masks || pipe->image.buf_dsc.filters != 9u
     || darktable.dump_pfm_pipe || darktable.bench_module || in == pipe->input
     || (blend && blend->mask_mode != DEVELOP_MASK_DISABLED)
     || cache->entries != DT_PIPECACHE_MIN || cache->data[current] != out || cache->data[other] != in
     || cache->size[other] / stride < (size_t)height || cache->size[current] / (4 * stride) < (size_t)height)
    return FALSE;

  const long page = sysconf(_SC_PAGESIZE);
  if(page <= 0) return FALSE;
  size_t workspace_stride = 0;
  char *const workspace = _mobile_xtrans_workspace(passes, &workspace_stride);
  if(!workspace) return FALSE;
  float *const edge = overlap ? dt_iop_image_alloc(width, overlap, 4) : NULL;
  if(overlap && !edge)
  {
    dt_free_align(workspace);
    return FALSE;
  }
  cache->hash[other] = DT_INVALID_HASH;
  uintptr_t begin = ((uintptr_t)in + page - 1) / page * page;
  for(int first = 0; first < height; first += rows)
  {
    const int past = MIN(first + rows, height);
    if(tile_rows)
    {
      // outer tiles use local coordinates. Preserve the rows that the
      // upstream copy would skip at the beginning of each later tile
      const int skip = first ? overlap : 0;
      const int top = first - skip;
      const int count = MIN(past + overlap, height) - top;
      float *const dest = out + (size_t)top * width * 4;
      if(skip) memcpy(edge, dest, stride * skip * 4);
      xtrans_markesteijn_interpolate(dest, in + (size_t)top * width, width, count,
                                     xtrans, passes, filters, 0, count, workspace, workspace_stride);
      if(skip) memcpy(dest, edge, stride * skip * 4);
    }
    else
      xtrans_markesteijn_interpolate(out + (size_t)first * width * 4, in, width, height,
                                     xtrans, passes, filters, first, past, workspace, workspace_stride);
    // the next tile reads its leading halo, including reflected pixels
    const int done = past == height ? height : past - MAX(overlap, 2 * pad + 2);
    const uintptr_t end = ((uintptr_t)in + stride * done) / page * page;
    if(end > begin)
    {
      madvise((void *)begin, end - begin, MADV_DONTNEED);
      begin = end;
    }
  }
  dt_free_align(edge);
  dt_free_align(workspace);
  return TRUE;
#else
  return FALSE;
#endif
}

/* keep the original Markesteijn tile grid, including the outer tiling
 * chosen by demosaic on smaller devices. Resample in image coordinates */
static gboolean _mobile_xtrans_bands(const dt_mobile_xtrans_key_t *key,
                                     const float *in, float *out, const uint32_t filters)
{
  const int width = key->input.width;
  const int height = key->input.height;
  const int passes = key->method == DT_IOP_DEMOSAIC_MARKESTEIJN_3 ? 3 : 1;
  const int pad = passes == 1 ? 12 : 17;
  const int border = key->overlap;
  const int rows = border ? key->tile_height - 2 * border
                          : 6 * (DT_MARKESTEIJN_TS - 2 * pad);
  const float scale = key->output.scale;
  if(height <= rows || !(scale >= 0.125f && scale < 1.0f)) return FALSE;

  // keep four output rows on either side of the split for the widest
  // interpolation kernel. The resampler checks every tap before use
  const int carry = (int)ceilf(8.0f / scale);
  if(rows < 2 * carry) return FALSE;
  const size_t stride = (size_t)width * 4;
  float *const band = dt_iop_image_alloc(width, rows + 2 * border + carry, 4);
  if(!band) return FALSE;
  // the number of directions and workers is fixed across this preview
  size_t workspace_stride = 0;
  char *const workspace = _mobile_xtrans_workspace(passes, &workspace_stride);
  if(!workspace)
  {
    dt_free_align(band);
    return FALSE;
  }
  int dst = 0;
  dt_mobile_module_timing_t *parts = dt_mobile_module_timing();
  for(int first = 0; first < height; first += rows)
  {
    const int past = MIN(first + rows, height);
    const int keep = first ? carry : 0;
    const int skip = first ? border : 0;
    if(border)
    {
      // the outer tile sees its own edges. Its top padding is replaced
      // by the preceding tile's final rows before filtering the join
      const int start = first - skip;
      const int count = MIN(height, past + border) - start;
      if(!xtrans_markesteijn_interpolate(band + stride * keep, in + (size_t)width * start,
                                         width, count, key->pattern, passes, filters, 0, count,
                                         workspace, workspace_stride))
        break;
      if(skip) memmove(band + stride * skip, band, stride * keep * sizeof(float));
    }
    else if(!xtrans_markesteijn_interpolate(band + stride * keep, in, width, height,
                                            key->pattern, passes, filters, first, past,
                                            workspace, workspace_stride))
      break;

    float *const src = band + stride * skip;
    const int end = past == height ? key->output.height
      : MIN(key->output.height, (int)floorf(past * scale) - 4);
    const gint64 start = parts ? g_get_monotonic_time() : 0;
    if(end <= dst || !dt_mobile_resample_xtrans_rows(key, out, src, first - keep, past, dst, end))
      break;
    if(parts) parts->resample_us += g_get_monotonic_time() - start;
    dst = end;
    if(dst == key->output.height) break;
    dt_iop_image_copy(band, src + stride * (keep + rows - carry), stride * carry);
  }
  dt_free_align(workspace);
  dt_free_align(band);
  return dst == key->output.height;
}
