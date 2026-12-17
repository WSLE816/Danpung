// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.grt;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;

/** Match DCore's NEMESIS storage check. Never launch a program via the alias. */
final class NemesisApps {
    private static final String APPS = "/data/nemesis/apps";
    private static final String MOVED = "/data/nemesis/storage/apps";
    static final String HELPER = APPS + "/danpung/bin/DCore";

    private NemesisApps() { }

    // KitKat has File.readlink but no public android.system.Os. A canonical
    // name alone would also accept relative and multi-hop links.
    private static String linkTarget() {
        try {
            Method read = File.class.getDeclaredMethod("readlink", String.class);
            read.setAccessible(true);
            return (String) read.invoke(null, APPS);
        } catch (Exception unavailable) {
            return null;
        }
    }

    static String physical(String path, String root, String link, String canonical) {
        if (!path.startsWith(APPS + "/") || path.contains("/../") || path.contains("/./")
                || path.endsWith("/..") || path.endsWith("/.")) return null;
        if (APPS.equals(root) && link == null) return path.equals(canonical) ? path : null;
        if (!MOVED.equals(root) || !MOVED.equals(link)) return null;
        String target = MOVED + path.substring(APPS.length());
        return target.equals(canonical) ? target : null;
    }

    static File resolve(File path) throws IOException {
        String name = path.getPath();
        if (!name.startsWith(APPS + "/")) return path;
        String root = new File(APPS).getCanonicalPath();
        String target = physical(name, root, APPS.equals(root) ? null : linkTarget(), path.getCanonicalPath());
        if (target == null) return null;
        File result = new File(target);
        return target.equals(result.getCanonicalPath()) ? result : null;
    }

    static File helper() throws IOException {
        File file = resolve(new File(HELPER));
        return file != null && file.isFile() && file.canExecute() ? file : null;
    }
}
