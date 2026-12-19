/* SPDX-License-Identifier: GPL-3.0-or-later */

// limit the working set even on devices with many CPU cores
enum { MOBILE_PNG_BYTES = 256 * 1024, MOBILE_PNG_WORKERS = 4 };

typedef struct dt_mobile_png_band_t
{
  uint8_t rows[MOBILE_PNG_BYTES];
  uint8_t compressed[2 * MOBILE_PNG_BYTES];
  uLong checksum;
  unsigned size;
} dt_mobile_png_band_t;

static inline uint8_t _mobile_paeth(const int value, const int left, const int up, const int corner)
{
  const int a = up - corner, b = left - corner;
  const int da = abs(a), db = abs(b), dc = abs(a + b);
  const int predictor = da <= db && da <= dc ? left : db <= dc ? up : corner;
  return (uint8_t)(value - predictor);
}

static void _mobile_png_encode(dt_mobile_png_band_t *band, const uint8_t *rgba, const int width,
                               const int first, const int count, const gboolean last)
{
  const size_t stride = (size_t)width * 4;
  const unsigned row_size = 1 + 3 * width;
  band->size = 0;
  for(int y = 0; y < count; y++)
  {
    const uint8_t *row = rgba + (first + y) * stride;
    uint8_t *out = band->rows + y * row_size;
    *out++ = PNG_FILTER_VALUE_PAETH;
    // Paeth uses the original preceding row even across band boundaries
    if(first + y == 0)
    {
      for(int x = 0; x < width; x++)
        for(int c = 0; c < 3; c++)
          out[3*x+c] = row[4*x+c] - (x ? row[4*x+c-4] : 0);
    }
    else
    {
      const uint8_t *up = row - stride;
      for(int c = 0; c < 3; c++) out[c] = row[c] - up[c];
      for(int x = 1; x < width; x++)
        for(int c = 0; c < 3; c++)
        {
          const int i = 4*x+c;
          out[3*x+c] = _mobile_paeth(row[i], row[i-4], up[i], up[i-4]);
        }
    }
  }

  // independent raw blocks share one zlib header and Adler-32 trailer.
  // sync flush aligns each nonfinal block on a byte boundary
  const unsigned bytes = count * row_size;
  band->checksum = adler32(1, band->rows, bytes);
  z_stream stream = { 0 };
  if(deflateInit2(&stream, 5, Z_DEFLATED, -15, 8, Z_HUFFMAN_ONLY) != Z_OK) return;
  stream.next_in = band->rows;
  stream.avail_in = bytes;
  stream.next_out = band->compressed;
  stream.avail_out = sizeof(band->compressed);
  const int result = deflate(&stream, last ? Z_FINISH : Z_SYNC_FLUSH);
  if(result == (last ? Z_STREAM_END : Z_OK) && !stream.avail_in && stream.avail_out)
    band->size = stream.total_out;
  if(!last) deflateReset(&stream);
  deflateEnd(&stream);
}

static void _mobile_png_write(png_structp png, dt_mobile_png_band_t *bands, const int workers,
                              const uint8_t *rgba, const int width, const int height)
{
  const unsigned row_size = 1 + 3 * width;
  const int rows = MOBILE_PNG_BYTES / row_size;
  const png_byte idat[] = "IDAT";
  const png_byte header[] = { 0x78, 0x01 };
  png_write_chunk(png, idat, header, sizeof(header));
  uLong checksum = 1;
  for(int first = 0; first < height;)
  {
    const int n = MIN(workers, 1 + (height - first - 1) / rows);
    DT_OMP_FOR_CAP_THREADS(n, )
    for(int k = 0; k < n; k++)
    {
      const int start = first + k * rows;
      const int count = MIN(rows, height - start);
      _mobile_png_encode(bands + k, rgba, width, start, count, start + count == height);
    }
    // only the calling thread owns libpng and its error handler
    for(int k = 0; k < n; k++)
    {
      const int count = MIN(rows, height - first);
      if(!bands[k].size) png_error(png, "PNG band compression failed");
      checksum = adler32_combine(checksum, bands[k].checksum, count * row_size);
      png_write_chunk(png, idat, bands[k].compressed, bands[k].size);
      first += count;
    }
  }
  png_byte trailer[4];
  png_save_uint_32(trailer, checksum);
  png_write_chunk(png, idat, trailer, sizeof(trailer));
  png_write_chunk(png, (const png_byte *)"IEND", NULL, 0);
}
