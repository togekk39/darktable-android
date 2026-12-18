/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <limits.h>

enum { MOBILE_XTRANS_TAPS = 64 };

static inline void _mobile_horizontal_sample(dt_aligned_pixel_t vhs, const float *in,
                                             const int *index, const float *kernel,
                                             const int count)
{
  for(int k = 0; k < count; k++)
  {
    dt_aligned_pixel_t tmp;
    copy_pixel(tmp, in + (size_t)index[k] * 4);
    for_each_channel(c, aligned(tmp,vhs:16))
      vhs[c] += tmp[c] * kernel[k];
  }
}

/* neighboring output rows share horizontal convolutions. Keep one vertical
 * footprint per worker and preserve the original vertical reduction order */
static gboolean _mobile_xtrans_rows(dt_aligned_pixel_t **lines, dt_aligned_pixel_t *rows,
                                    int *tags, const uint32_t slots, const float *input,
                                    const size_t stride, const int *indices, const int count,
                                    const int width, const int *lengths, const int *index,
                                    const float *kernel)
{
  int low = INT_MAX, high = 0;
  for(int k = 0; k < count; k++)
  {
    low = MIN(low, indices[k]);
    high = MAX(high, indices[k]);
  }
  if(high - low >= (int)slots) return FALSE;

  for(int k = 0; k < count; k++)
  {
    const int y = indices[k];
    const uint32_t slot = y & (slots - 1);
    lines[k] = rows + (size_t)slot * width;
    if(tags[slot] == y + 1) continue;

    const float *in = input + (size_t)y * stride;
    size_t offset = 0;
    for(int x = 0; x < width; x++)
    {
      dt_aligned_pixel_t pixel = { 0.0f };
      _mobile_horizontal_sample(pixel, in, index + offset, kernel + offset, lengths[x]);
      copy_pixel(lines[k][x], pixel);
      offset += lengths[x];
    }
    tags[slot] = y + 1;
  }
  return TRUE;
}
