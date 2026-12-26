/* SPDX-License-Identifier: GPL-3.0-or-later */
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
    if(end <= dst || !dt_mobile_resample_xtrans_rows(key, out, src, first - keep, past, dst, end))
      break;
    dst = end;
    if(dst == key->output.height) break;
    dt_iop_image_copy(band, src + stride * (keep + rows - carry), stride * carry);
  }
  dt_free_align(workspace);
  dt_free_align(band);
  return dst == key->output.height;
}
