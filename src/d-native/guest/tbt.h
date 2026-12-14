/* SPDX-License-Identifier: GPL-3.0-or-later */
typedef int (*send_tbt)(void *, void *, int, int, int, int, int, int, int, int, int);
int run_tbt(const void **, void *, void *, send_tbt, int *, int);
