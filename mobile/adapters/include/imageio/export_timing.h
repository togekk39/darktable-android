/* SPDX-License-Identifier: GPL-3.0-or-later */
#pragma once

#include <stdint.h>

// the synchronous benchmark caller owns this record for one preview or export
typedef struct dt_mobile_export_timing_t
{
  int64_t pipeline_us, pack_us, png_us, write_us;
  int packed, png_workers;
  void (*module)(void *context, const char *op, int instance, int64_t elapsed_us, int reused);
  void *context;
} dt_mobile_export_timing_t;

dt_mobile_export_timing_t *dt_mobile_set_export_timing(dt_mobile_export_timing_t *next);
dt_mobile_export_timing_t *dt_mobile_current_export_timing(void);
