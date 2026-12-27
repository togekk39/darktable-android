/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <limits.h>

enum { MOBILE_XTRANS_TAPS = 64 };

// reduce neighboring pixels together while keeping the exact pairings of
// the upstream power-of-two reduction, including zero padding at the edges
static void _mobile_xtrans_reduce(float *out, dt_aligned_pixel_t **lines, const float *kernel,
                                  const int width, const int count, const int taps)
{
  enum { columns = 16 };
  dt_aligned_pixel_t rows[MOBILE_XTRANS_TAPS][columns];
  for(int x = 0; x < width; x += columns)
  {
    const int n = MIN(width - x, columns);
    for(int y = 0; y < count; y++)
      for(int i = 0; i < n; i++)
        for_each_channel(c)
          rows[y][i][c] = lines[y][x+i][c] * kernel[y];
    for(int y = count; y < taps; y++)
      memset(rows[y], 0, n * sizeof(dt_aligned_pixel_t));
    for(int step = taps / 2; step; step >>= 1)
      for(int y = 0; y < step; y++)
        for(int i = 0; i < n; i++)
          for_each_channel(c)
            rows[y][i][c] += rows[y+step][i][c];
    for(int i = 0; i < n; i++)
      copy_pixel_nontemporal(out + 4 * (x+i), rows[0][i]);
  }
}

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

// Interior taps form a contiguous span. Check once per output column,
// leaving reflected and clipped edges on the indexed path.
static void _mobile_xtrans_starts(int *starts, const int width, const int *lengths, const int *index)
{
  for(int x = 0; x < width; x++)
  {
    const int n = lengths[x];
    starts[x] = n ? index[0] : -1;
    for(int i = 1; i < n; i++)
      if(index[i] != index[0] + i)
      {
        starts[x] = -1;
        break;
      }
    index += n;
  }
}

/* neighboring output rows share horizontal convolutions. Keep one vertical
 * footprint per worker and preserve the original vertical reduction order */
static gboolean _mobile_xtrans_rows(dt_aligned_pixel_t **lines, dt_aligned_pixel_t *rows,
                                    int *tags, const uint32_t slots, const float *input,
                                    const size_t stride, const int *indices, const int count,
                                    const int width, const int *lengths, const int *index,
                                    const float *kernel, const int *starts)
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
      // interleave two independent sums with matching footprints.
      // Keep the original tap order and the indexed path for edges
      const int n = lengths[x];
      if(x + 1 < width && n == lengths[x+1] && starts[x] >= 0 && starts[x+1] >= 0)
      {
        const float *src = in + (size_t)starts[x] * 4;
        const float *next = in + (size_t)starts[x+1] * 4;
        const float *weights = kernel + offset;
        dt_aligned_pixel_t right = { 0.0f };
        for(int i = 0; i < n; i++)
        {
          dt_aligned_pixel_t a, b;
          copy_pixel(a, src + (size_t)i * 4);
          copy_pixel(b, next + (size_t)i * 4);
          for_each_channel(c, aligned(a,b,pixel,right:16))
          {
            pixel[c] += a[c] * weights[i];
            right[c] += b[c] * weights[i+n];
          }
        }
        copy_pixel(lines[k][x], pixel);
        x++;
        copy_pixel(lines[k][x], right);
        offset += 2 * n;
        continue;
      }
      _mobile_horizontal_sample(pixel, in, index + offset, kernel + offset, n);
      copy_pixel(lines[k][x], pixel);
      offset += n;
    }
    tags[slot] = y + 1;
  }
  return TRUE;
}
