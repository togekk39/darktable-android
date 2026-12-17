/* SPDX-License-Identifier: GPL-3.0-or-later */
#pragma once
static inline gchar *dt_mobile_style_directory(const char *sharedir)
{
  // the embedded editor has no style picker and clears the export style.
  // Avoid importing hundreds of XML styles into each temporary database
  if(!g_strcmp0(darktable.progname, "darktable-mobile")) return NULL;
#ifdef __ANDROID__
  (void)sharedir;
  return g_build_filename(darktable.datadir, "styles", NULL);
#else
  return g_build_filename(sharedir, "darktable/styles", NULL);
#endif
}
