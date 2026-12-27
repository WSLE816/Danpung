// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 단풍 버전 하나(1.0.3-r4). 태그와 설치 ZIP 이름, NEMESIS 패키지 버전은 모두 여기서 만든다. */
final class UpdateVersion implements Comparable<UpdateVersion> {
    private static final String NUMBER = "(0|[1-9][0-9]{0,2})";
    private static final Pattern FORM =
        Pattern.compile(NUMBER + "\\." + NUMBER + "\\." + NUMBER + "-r" + NUMBER);
    private final int[] parts = new int[4];

    private UpdateVersion(Matcher m) {
        for (int i = 0; i < 4; i++) parts[i] = Integer.parseInt(m.group(i + 1));
    }

    /** 형식이 다르면 null. */
    static UpdateVersion parse(String text) {
        Matcher m = FORM.matcher(text == null ? "" : text);
        return m.matches() ? new UpdateVersion(m) : null;
    }

    static UpdateVersion ofTag(String tag) {
        return tag != null && tag.startsWith("v") ? parse(tag.substring(1)) : null;
    }

    String tag() { return "v" + this; }
    String asset() { return "Danpung_" + this + UpdateCatalog.ASSET_END; }
    String packageVersion() { return parts[0] + "." + parts[1] + "." + parts[2] + "." + parts[3]; }

    @Override public int compareTo(UpdateVersion other) {
        for (int i = 0; i < 4; i++) if (parts[i] != other.parts[i]) return parts[i] < other.parts[i] ? -1 : 1;
        return 0;
    }

    @Override public boolean equals(Object other) {
        return other instanceof UpdateVersion && compareTo((UpdateVersion) other) == 0;
    }

    @Override public int hashCode() { return toString().hashCode(); }

    @Override public String toString() { return parts[0] + "." + parts[1] + "." + parts[2] + "-r" + parts[3]; }
}
