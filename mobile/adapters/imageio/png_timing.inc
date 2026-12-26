/* SPDX-License-Identifier: GPL-3.0-or-later */
#include "imageio/export_timing.h"

// libpng writes chunks on the calling thread, including for parallel bands
static void _mobile_png_timed_write(png_structp png, png_bytep data, png_size_t length)
{
  FILE *file = png_get_io_ptr(png);
  dt_mobile_export_timing_t *timing = dt_mobile_current_export_timing();
  const gint64 start = g_get_monotonic_time();
  const size_t written = fwrite(data, 1, length, file);
  timing->write_us += g_get_monotonic_time() - start;
  if(written != length) png_error(png, "write failed");
}

static int _mobile_png_close(FILE *file, dt_mobile_export_timing_t *timing, const gint64 start)
{
  const gint64 before = timing ? g_get_monotonic_time() : 0;
  const int failed = fclose(file) != 0;
  if(timing)
  {
    const gint64 end = g_get_monotonic_time();
    timing->write_us += end - before;
    timing->png_us = end - start - timing->write_us;
  }
  return failed;
}
