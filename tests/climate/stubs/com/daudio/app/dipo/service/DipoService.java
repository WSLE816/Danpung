// SPDX-License-Identifier: GPL-3.0-or-later
package com.daudio.app.dipo.service;

/** The three public answers of the stock service that both firmware generations share. */
public class DipoService {
    public static DipoService live;
    public static int reads;
    public static boolean unreadable;
    /** the current user's split setting, and whether the LCD size taken at service start is the full one */
    public boolean split, full = true;

    public static DipoService bC() {
        return live;
    }

    public final boolean fx() {
        if (unreadable) throw new IllegalStateException("no LCD size yet");
        return full;
    }

    public final boolean fy() {
        reads++;
        if (unreadable) throw new IllegalStateException("no profile yet");
        return split;
    }
}
