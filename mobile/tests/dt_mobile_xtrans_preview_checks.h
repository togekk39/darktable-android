/* SPDX-License-Identifier: GPL-3.0-or-later */
#pragma once

#include "common/interpolation.h"
#include "imageio/png_filter.h"
#include "imageio/xtrans_export.h"
#include "imageio/xtrans_preview.h"
#include <limits.h>
#include <png.h>
#include <zlib.h>
#include "../adapters/imageio/png_bands.inc"

static int mobile_xtrans_row_checks(void)
{
  const dt_mobile_xtrans_key_t key = {
    .input = { 0, 0, 33, 75, 1.0f },
    .output = { 0, 0, 11, 25, 1.0f / 3.0f }
  };
  float DT_ALIGNED_ARRAY input[33 * 75 * 4];
  float DT_ALIGNED_ARRAY full[11 * 25 * 4] = { 0 };
  float DT_ALIGNED_ARRAY bands[11 * 25 * 4] = { 0 };
  for(size_t k = 0; k < G_N_ELEMENTS(input); k++)
    input[k] = ((k * 23) % 127) / 127.0f;
  const dt_interpolation_t *itor = dt_interpolation_new(DT_INTERPOLATION_USERPREF);
  dt_interpolation_resample_roi(itor, full, &key.output, input, &key.input);
  CHECK(dt_mobile_resample_xtrans_rows(&key, bands, input, 0, 48, 0, 12));
  CHECK(dt_mobile_resample_xtrans_rows(&key, bands, input + 20 * 33 * 4, 20, 75, 12, 25));
  CHECK(!memcmp(full, bands, sizeof(full)));
  // mirrored edge taps and interior rows shared by successive output lines
  memset(bands, 0, sizeof(bands));
  CHECK(dt_mobile_resample_xtrans_rows(&key, bands, input, 0, 30, 0, 6));
  CHECK(dt_mobile_resample_xtrans_rows(&key, bands, input + 6 * 33 * 4, 6, 63, 6, 17));
  CHECK(dt_mobile_resample_xtrans_rows(&key, bands, input + 39 * 33 * 4, 39, 75, 17, 25));
  CHECK(!memcmp(full, bands, sizeof(full)));
  // the first rows of the second band need samples from the previous band
  CHECK(!dt_mobile_resample_xtrans_rows(&key, bands, input + 45 * 33 * 4, 45, 75, 12, 25));
  CHECK(!dt_mobile_resample_xtrans_rows(&key, bands, input, 0, 75, 0, 26));
  return 1;
failed:
  return 0;
}

static void mobile_png_collect(png_structp png, png_bytep data, png_size_t size)
{
  g_byte_array_append(png_get_io_ptr(png), data, size);
}

static int mobile_png_band_checks(void)
{
  // reuse both streams before finishing with a short band
  enum { width = 701, height = 4 * (MOBILE_PNG_BYTES / (3 * width + 1)) + 3, pixels = width * height };
  uint8_t *rgba = g_malloc(4 * pixels);
  uint8_t *rgb = g_malloc(3 * pixels);
  dt_mobile_png_band_t *bands = _mobile_png_bands_new(2);
  GByteArray *file = g_byte_array_new();
  png_structp png = png_create_write_struct(PNG_LIBPNG_VER_STRING, NULL, NULL, NULL);
  png_infop info = png ? png_create_info_struct(png) : NULL;
  png_image image = { .version = PNG_IMAGE_VERSION };
  int success = 0;
  CHECK(png && info && bands);
  if(setjmp(png_jmpbuf(png))) goto failed;
  for(size_t k = 0; k < 4 * pixels; k++) rgba[k] = (k * 37 + (k >> 5) * 19) & 255;
  png_set_write_fn(png, file, mobile_png_collect, NULL);
  png_set_IHDR(png, info, width, height, 8, PNG_COLOR_TYPE_RGB, PNG_INTERLACE_NONE,
              PNG_COMPRESSION_TYPE_DEFAULT, PNG_FILTER_TYPE_DEFAULT);
  png_write_info(png, info);
  _mobile_png_write(png, bands, 2, rgba, width, height);
  CHECK(png_image_begin_read_from_memory(&image, file->data, file->len));
  CHECK(image.width == width && image.height == height);
  image.format = PNG_FORMAT_RGB;
  CHECK(png_image_finish_read(&image, NULL, rgb, 0, NULL));
  for(int k = 0; k < pixels; k++) CHECK(!memcmp(rgb + k * 3, rgba + k * 4, 3));
  success = 1;
failed:
  png_image_free(&image);
  png_destroy_write_struct(&png, &info);
  g_byte_array_unref(file);
  _mobile_png_bands_free(bands, 2);
  g_free(rgb);
  g_free(rgba);
  return success;
}

static int mobile_png_filter_checks(void)
{
  uint8_t pixels[128][128][4] = { 0 };
  uint8_t *data = &pixels[0][0][0];
  CHECK(!dt_mobile_png_use_huffman(NULL, 128, 128));
  for(int y = 0; y < 128; y++)
    for(int x = 0; x < 128; x++) pixels[y][x][3] = x + y;
  // alpha alone does not make a flat RGB image detailed
  CHECK(!dt_mobile_png_use_huffman(data, 128, 128));
  for(int y = 0; y < 128; y++)
    for(int x = 0; x < 128; x++) pixels[y][x][0] = x + y;
  CHECK(dt_mobile_png_use_huffman(data, 128, 128));
  CHECK(!dt_mobile_png_use_huffman(data, 127, 128));
  return 1;
failed:
  return 0;
}

static int mobile_export_buffer_checks(void)
{
  dt_dev_pixelpipe_t *pipe = g_new0(dt_dev_pixelpipe_t, 1);
  pipe->type = DT_DEV_PIXELPIPE_EXPORT;
  for(int active = 0; active < DT_PIPECACHE_MIN; active++)
  {
    CHECK(dt_dev_pixelpipe_cache_init(pipe, DT_PIPECACHE_MIN, 4096, 0));
    pipe->backbuf = pipe->cache.data[active];
    dt_dev_pixelpipe_cache_checkmem(pipe, FALSE);
    CHECK(pipe->cache.allmem == 4096 * DT_PIPECACHE_MIN);
    dt_dev_pixelpipe_cache_checkmem(pipe, TRUE);
    dt_dev_pixelpipe_cache_checkmem(pipe, TRUE);
    CHECK(pipe->cache.allmem == 4096 && pipe->cache.data[active] == pipe->backbuf);
    CHECK(!pipe->cache.data[1 - active]);
    dt_dev_pixelpipe_cache_cleanup(pipe);
  }
  pipe->backbuf = NULL;
  CHECK(dt_dev_pixelpipe_cache_init(pipe, DT_PIPECACHE_MIN, 0, 0));
  CHECK(!pipe->cache.allmem);
  const dt_iop_roi_t roi = { 0, 0, 13, 67, 1.0f };
  const size_t stride = roi.width * sizeof(dt_aligned_pixel_t);
  void *input = NULL, *spare = NULL;
  dt_iop_buffer_dsc_t *format = &pipe->dsc;
  dt_dev_pixelpipe_cache_get(pipe, DT_INVALID_HASH, stride * 33, &spare, &format, NULL, FALSE);
  dt_dev_pixelpipe_cache_get(pipe, DT_INVALID_HASH, stride * 67, &input, &format, NULL, FALSE);
  CHECK(spare && input && pipe->cache.allmem == stride * 100);
  CHECK(dt_mobile_xtrans_export_rows(&pipe->cache, input, format, &roi) == 32);
  CHECK(!dt_mobile_xtrans_export_rows(&pipe->cache, spare, format, &roi));
  CHECK(!dt_mobile_xtrans_export_rows(&pipe->cache, input, &pipe->dsc, &roi));
  dt_iop_roi_t oversized = roi;
  oversized.height++;
  CHECK(!dt_mobile_xtrans_export_rows(&pipe->cache, input, format, &oversized));
  dt_mobile_xtrans_cache_t preview = { 0 };
  pipe->xtrans_preview = &preview;
  pipe->image.buf_dsc.filters = 9u;
  dt_dev_pixelpipe_cache_get(pipe, DT_INVALID_HASH, stride * 4, &spare, &format, NULL, FALSE);
  CHECK(spare && pipe->cache.allmem == stride * 71 && pipe->cache.data[0] == input);
  dt_dev_pixelpipe_cache_cleanup(pipe);
  g_free(pipe);
  return 1;
failed:
  dt_dev_pixelpipe_cache_cleanup(pipe);
  g_free(pipe);
  return 0;
}

static int mobile_export_pack_checks(void)
{
  const size_t counts[] = { 1, 1023, 1024, 1025, 4096, 16385, 69713 };
  const size_t capacity = counts[G_N_ELEMENTS(counts) - 1];
  dt_dev_pixelpipe_t *pipe = g_new0(dt_dev_pixelpipe_t, 1);
  uint8_t *reference = g_malloc(4 * capacity);
  CHECK(dt_dev_pixelpipe_cache_init(pipe, DT_PIPECACHE_MIN, 4 * sizeof(float) * capacity, 0));
  pipe->dsc.channels = 4;
  pipe->dsc.datatype = TYPE_FLOAT;
  float *source = pipe->backbuf = pipe->cache.data[0];
  CHECK(!dt_mobile_xtrans_pack(pipe, capacity));
  pipe->mobile_xtrans_export = TRUE;
  CHECK(!dt_mobile_xtrans_pack(pipe, capacity + 1));
  pipe->input = source;
  CHECK(!dt_mobile_xtrans_pack(pipe, capacity));
  pipe->input = NULL;
  pipe->cache.calls = 1;
  CHECK(!dt_mobile_xtrans_pack(pipe, capacity));
  pipe->cache.calls = 0;
  for(size_t k = 0; k < G_N_ELEMENTS(counts); k++)
  {
    const size_t count = counts[k];
    for(size_t i = 0; i < 4 * count; i++)
      source[i] = (float)((int)(i % 1301) - 128) / 1024.0f;
    dt_display_to_8bit_pixels(source, reference, count, FALSE);
    CHECK(dt_mobile_xtrans_pack(pipe, count));
    CHECK(!memcmp(source, reference, 4 * count));
  }
  dt_dev_pixelpipe_cache_cleanup(pipe);
  g_free(reference);
  g_free(pipe);
  return 1;
failed:
  dt_dev_pixelpipe_cache_cleanup(pipe);
  g_free(reference);
  g_free(pipe);
  return 0;
}

static int mobile_crop_input_checks(void)
{
  dt_dev_pixelpipe_t *pipe = g_new0(dt_dev_pixelpipe_t, 1);
  dt_iop_module_t module = { .op = "crop" };
  dt_dev_pixelpipe_iop_t piece = { .module = &module, .buf_in = { 0, 0, 4160, 6240, 1.0f } };
  pipe->iscale = 1.0f;
  pipe->iwidth = pipe->image.width = 6240;
  pipe->iheight = pipe->image.height = 4160;
  pipe->nodes = g_list_append(NULL, &piece);
  int width = 0, height = 0;
  dt_mobile_xtrans_crop_input(pipe, &width, &height);
  CHECK(width == 4160 && height == 6240);
  pipe->iscale = 2.0f;
  dt_mobile_xtrans_crop_input(pipe, &width, &height);
  CHECK(!width && !height);
  pipe->iscale = 1.0f;
  pipe->nodes = g_list_append(pipe->nodes, &piece);
  dt_mobile_xtrans_crop_input(pipe, &width, &height);
  CHECK(!width && !height);
  g_list_free(pipe->nodes);
  g_free(pipe);
  return 1;
failed:
  g_list_free(pipe->nodes);
  g_free(pipe);
  return 0;
}

static int mobile_xtrans_preview_checks(void)
{
  dt_mobile_xtrans_cache_t cache = { .pixels = NULL };
  CHECK(mobile_xtrans_row_checks());
  CHECK(mobile_png_filter_checks());
  CHECK(mobile_png_band_checks());
  CHECK(mobile_export_buffer_checks());
  CHECK(mobile_export_pack_checks());
  CHECK(mobile_crop_input_checks());
  dt_mobile_xtrans_key_t key = {
    .input = { 0, 0, 17, 19, 1.0f },
    .output = { 0, 0, 8, 9, 0.5f },
    .tile_height = 19
  };
  float sensor[17 * 19] = { 0.0f };
  float pixels[8 * 9 * 4] = { 1.0f };
  float restored[8 * 9 * 4] = { 0.0f };
  dt_mobile_xtrans_digest(&key, sensor);
  CHECK(dt_mobile_xtrans_bytes(&key.output) == sizeof(pixels));
  CHECK(!dt_mobile_xtrans_restore(&cache, &key, restored));
  dt_mobile_xtrans_store(&cache, &key, pixels);
  pixels[0] = 2.0f;
  dt_mobile_xtrans_key_t next = key;
  dt_mobile_xtrans_digest(&next, sensor);
  CHECK(dt_mobile_xtrans_restore(&cache, &next, restored));
  CHECK(restored[0] == 1.0f);
  restored[0] = 3.0f;
  CHECK(dt_mobile_xtrans_restore(&cache, &next, restored));
  CHECK(restored[0] == 1.0f);

  // a single edited photosite anywhere in the input must invalidate the preview
  for(size_t k = 0; k <= DT_MOBILE_XTRANS_CHUNKS; k++)
  {
    const size_t i = k * (G_N_ELEMENTS(sensor) - 1) / DT_MOBILE_XTRANS_CHUNKS;
    sensor[i] = 1.0f;
    dt_mobile_xtrans_digest(&next, sensor);
    CHECK(!dt_mobile_xtrans_restore(&cache, &next, restored));
    CHECK(!cache.pixels);
    sensor[i] = 0.0f;
    dt_mobile_xtrans_store(&cache, &key, pixels);
    CHECK(cache.pixels);
  }
  dt_mobile_xtrans_key_t changed[] = { key, key, key, key, key, key, key };
  changed[0].input.x++;
  changed[1].output.scale = 0.49f;
  changed[2].pattern[5][5]++;
  changed[3].method++;
  changed[4].smoothing++;
  changed[5].tile_height--;
  changed[6].overlap++;
  for(size_t k = 0; k < G_N_ELEMENTS(changed); k++)
  {
    dt_mobile_xtrans_store(&cache, &key, pixels);
    CHECK(cache.pixels);
    CHECK(!dt_mobile_xtrans_restore(&cache, &changed[k], restored));
    CHECK(!cache.pixels);
  }
  // switching key types, changing a sensor sample or resizing must miss
  uint16_t raw[17 * 19] = { 0 };
  uint8_t hashes[DT_MOBILE_XTRANS_CHUNKS][32];
  dt_mobile_xtrans_hash_bytes(hashes, raw, sizeof(raw));
  raw[0] = raw[G_N_ELEMENTS(raw) - 1] = 1;
  dt_mobile_xtrans_hash_bytes(next.digest, raw, sizeof(raw));
  CHECK(memcmp(hashes[0], next.digest[0], 32));
  CHECK(memcmp(hashes[DT_MOBILE_XTRANS_CHUNKS - 1], next.digest[DT_MOBILE_XTRANS_CHUNKS - 1], 32));
  dt_mobile_xtrans_store(&cache, &key, pixels);
  CHECK(!dt_mobile_xtrans_select(&cache, hashes[0], &key.input, &key.output));
  CHECK(!cache.pixels && cache.from_sensor);
  dt_mobile_xtrans_store(&cache, &key, pixels);
  CHECK(dt_mobile_xtrans_select(&cache, hashes[0], &key.input, &key.output));
  CHECK(!dt_mobile_xtrans_select(&cache, hashes[0], &changed[0].input, &key.output));
  CHECK(!cache.pixels);
  dt_mobile_xtrans_store(&cache, &key, pixels);
  CHECK(!dt_mobile_xtrans_select(&cache, hashes[0], &key.input, &changed[1].output));
  CHECK(!cache.pixels);
  dt_mobile_xtrans_store(&cache, &key, pixels);
  CHECK(!dt_mobile_xtrans_select(&cache, next.digest[0], &key.input, &key.output));
  CHECK(!cache.pixels);
  dt_mobile_xtrans_store(&cache, &key, pixels);
  CHECK(!dt_mobile_xtrans_select(&cache, NULL, &key.input, &key.output));
  CHECK(!cache.from_sensor && !cache.pixels);
  key.output.width = key.output.height = 2048;
  CHECK(dt_mobile_xtrans_bytes(&key.output) == 64 * DT_MEGA);
  key.output.width++;
  CHECK(!dt_mobile_xtrans_bytes(&key.output));
  key.output.width = key.output.height = INT_MAX;
  CHECK(!dt_mobile_xtrans_bytes(&key.output));
  key.output.height = 0;
  CHECK(!dt_mobile_xtrans_bytes(&key.output));
  return 1;

failed:
  g_free(cache.pixels);
  return 0;
}
