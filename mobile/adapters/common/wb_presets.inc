/* SPDX-License-Identifier: GPL-3.0-or-later */
#include "common/whitebalance.h"

/* Rows share make and model strings. Track allocations as they are parsed
 * so an empty model or an incomplete row also gets cleaned up exactly once. */
static GPtrArray *_wb_preset_strings;

static char *_own_wb_string(char *text)
{
  g_ptr_array_add(_wb_preset_strings, text);
  return text;
}

void dt_mobile_wb_presets_cleanup(void)
{
  g_clear_pointer(&_wb_preset_strings, g_ptr_array_unref);
  g_clear_pointer(&wb_presets, free);
  wb_presets_count = 0;
  wb_presets_size = 0;
}
