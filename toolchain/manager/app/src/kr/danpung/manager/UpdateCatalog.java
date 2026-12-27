// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 공개 저장소의 정식판 목록. 주소는 버전으로만 만들고 응답에 적힌 주소는 쓰지 않는다. */
final class UpdateCatalog {
    static final String ASSET_END = "_Native_Install.zip";
    /** 설치 ZIP의 크기 제한. 1.0.3-r4는 4.8 MB다. */
    static final long MAX_ASSET = 16 * 1024 * 1024;
    private static final String REPOSITORY = "WSLE816/Danpung";
    private static final String SITE = "https://" + UpdateHttp.SITE + "/" + REPOSITORY + "/releases";
    private static final String LIST = "https://" + UpdateHttp.API + "/repos/" + REPOSITORY + "/releases?per_page=30";
    private static final int MAX_LIST = 2 * 1024 * 1024, MAX_SUMS = 4096;
    private static final Pattern FEED_ID =
        Pattern.compile("<id>tag:github\\.com,2008:Repository/[0-9]{1,20}/(v[0-9.r-]{1,20})</id>");

    private UpdateCatalog() {}

    /** 고를 수 있는 정식판 하나. */
    static final class Release implements Comparable<Release> {
        final UpdateVersion version;
        /** 모르면 0. */
        final long size;
        /** GitHub가 알린 설치 ZIP의 SHA-256. 조회 제한 때문에 못 받았으면 null이고 confirm()이 채운다. */
        final String sha256;

        Release(UpdateVersion version, long size, String sha256) {
            this.version = version;
            this.size = size;
            this.sha256 = sha256;
        }

        String url() { return file(version, version.asset()); }

        @Override public int compareTo(Release other) { return other.version.compareTo(version); }
    }

    private static String file(UpdateVersion version, String name) { return SITE + "/download/" + version.tag() + "/" + name; }

    /** 하루 한 번 하는 자동 확인. 본문 없이 최신 태그만 읽으며 API 조회 횟수를 쓰지 않는다. */
    static UpdateVersion latest(UpdateHttp http, UpdateWatch watch) throws UpdateFailure {
        String target = http.target(SITE + "/latest", watch), tag = SITE + "/tag/";
        UpdateVersion version = target.startsWith(tag) ? UpdateVersion.ofTag(target.substring(tag.length())) : null;
        if (version == null) throw new UpdateFailure("data");
        return version;
    }

    /** 고를 수 있는 정식판과, 설치된 버전이 최신인지에 대한 답. */
    static final class Listing {
        /** 새 버전이 앞에 온다. 비어 있지 않다. */
        final List<Release> releases;
        private final UpdateVersion latest;

        Listing(List<Release> releases, UpdateVersion latest) {
            this.releases = Collections.unmodifiableList(releases);
            this.latest = latest;
        }

        /**
         * newer(고를 수 있는 새 버전이 있음), current(최신), unknown(최신 버전을 읽지 못함). 최신이라는 안내는 current일 때만 쓴다.
         * 새 버전의 파일이 아직 올라오지 않았거나 지문이 없으면 목록에서 빠지므로, 목록만 보고 최신이라고 판단하면 틀린다.
         */
        String state(UpdateVersion installed) {
            if (installed == null) return "unknown";
            if (releases.get(0).version.compareTo(installed) > 0) return "newer";
            return latest != null && latest.compareTo(installed) <= 0 ? "current" : "unknown";
        }

        /**
         * 공개를 중단했을 수 있는지. 받아 둔 파일은 목록에서 빠진 뒤에도 남으므로 설치하기 전에도 본다.
         * 빈 값(GitHub가 정식판으로 알림), unsure(피드로만 읽어 모름), absent(정식판 목록에 없음). 목록은 최근 30개뿐이라 absent도 단정은 아니다.
         */
        String doubt(UpdateVersion version) {
            if (version.equals(latest)) return "";
            if (releases.get(0).sha256 == null) return "unsure";
            for (Release release : releases) if (release.version.equals(version)) return "";
            return "absent";
        }
    }

    /**
     * 정식판 목록. API 조회는 IP마다 시간당 60회라 여러 차가 주소를 나눠 쓰면 막힐 수 있다. 그때는 피드에서 태그를 읽는다.
     * 하나도 읽지 못했으면 빈 목록을 돌려주지 않고 실패로 끝낸다. installed는 지금 설치된 버전이다.
     */
    static Listing load(UpdateHttp http, UpdateVersion installed, UpdateWatch watch) throws UpdateFailure {
        List<Release> found = null;
        UpdateFailure limit = null;
        try {
            found = releases(http.text(LIST, MAX_LIST, watch));
            if (found.isEmpty()) throw new UpdateFailure("data");
        } catch (UpdateFailure failure) {
            if (!"limit".equals(failure.word)) throw failure;
            limit = failure;
        }
        UpdateVersion latest = null;
        try {
            latest = latest(http, watch);
            if (found == null) found = feed(http.text(SITE + ".atom", MAX_LIST, watch), latest, installed);
        } catch (UpdateFailure failure) {
            watch.check();
        }
        if (found == null || found.isEmpty()) throw limit;
        return new Listing(found, latest);
    }

    /**
     * 받기 직전에 SHA256SUMS를 다시 읽는다. 올린 파일은 나중에 바뀔 수 있어 목록을 받을 때의 값만 믿지 않는다.
     * 두 값이 다르거나 파일에 이 버전의 줄이 없으면 받지 않는다. 파일 자체가 없을 때만 API의 지문을 그대로 쓴다.
     */
    static Release confirm(UpdateHttp http, Release release, UpdateWatch watch) throws UpdateFailure {
        String sums;
        try {
            sums = http.text(file(release.version, "SHA256SUMS"), MAX_SUMS, watch);
        } catch (UpdateFailure failure) {
            if ("missing".equals(failure.word) && release.sha256 != null) return release;
            throw failure;
        }
        String listed = sum(sums, release.version);
        if (release.sha256 != null && !release.sha256.equals(listed)) throw new UpdateFailure("differs");
        return new Release(release.version, release.size, listed);
    }

    /** API 응답에서 조건을 모두 갖춘 정식판만 고른다. 하나가 이상하면 그 판만 뺀다. */
    static List<Release> releases(String json) throws UpdateFailure {
        Object root = UpdateJson.parse(json);
        if (!(root instanceof List)) throw new UpdateFailure("data");
        List<Release> out = new ArrayList<Release>();
        for (Object entry : (List<?>) root) {
            Release release = entry instanceof Map ? release((Map<?, ?>) entry) : null;
            if (release != null) out.add(release);
        }
        Collections.sort(out);
        return out;
    }

    private static Release release(Map<?, ?> entry) {
        if (!Boolean.FALSE.equals(entry.get("draft")) || !Boolean.FALSE.equals(entry.get("prerelease"))) return null;
        Object tag = entry.get("tag_name"), assets = entry.get("assets");
        UpdateVersion version = tag instanceof String ? UpdateVersion.ofTag((String) tag) : null;
        if (version == null || !(assets instanceof List)) return null;
        Map<?, ?> install = null;
        for (Object item : (List<?>) assets) {
            Object name = item instanceof Map ? ((Map<?, ?>) item).get("name") : null;
            if (!(name instanceof String) || !((String) name).endsWith(ASSET_END)) continue;
            if (install != null) return null;
            install = (Map<?, ?>) item;
        }
        if (install == null || !version.asset().equals(install.get("name")) || !"uploaded".equals(install.get("state")))
            return null;
        Object size = install.get("size"), digest = install.get("digest");
        if (!(size instanceof Long) || (Long) size <= 0 || (Long) size > MAX_ASSET
                || !(digest instanceof String) || !((String) digest).matches("sha256:[0-9a-f]{64}")) return null;
        return new Release(version, (Long) size, ((String) digest).substring(7));
    }

    /**
     * 피드는 시험판과 내린 버전을 구분하지 않는다. 새 버전은 GitHub가 최신 정식판으로 알린 하나만 고르고, 설치된 버전과 돌아갈 수 있는
     * 이전 버전은 모두 고른다. 지문이 없으므로 confirm()에서 SHA256SUMS가 없는 버전이 빠지고, 받은 다음에는 UpdatePackage가 시험판을
     * 거절한다. 파일을 남긴 채 내린 정식판은 구분하지 못하므로 화면에서 알린다.
     */
    static List<Release> feed(String xml, UpdateVersion latest, UpdateVersion installed) {
        List<Release> out = new ArrayList<Release>();
        Matcher m = FEED_ID.matcher(xml);
        while (m.find()) {
            UpdateVersion version = UpdateVersion.ofTag(m.group(1));
            if (version != null && (version.equals(latest) || UpdateOffer.older(version) != null
                    && version.compareTo(latest) < 0 && version.compareTo(installed) <= 0)) out.add(new Release(version, 0, null));
        }
        Collections.sort(out);
        return out;
    }

    /** SHA256SUMS에서 이 버전의 Native 설치 ZIP 한 줄을 찾는다. */
    static String sum(String text, UpdateVersion version) throws UpdateFailure {
        String found = null;
        for (String line : text.split("\n")) {
            if (!line.trim().endsWith(ASSET_END)) continue;
            if (found != null || !line.matches("[0-9a-f]{64} [ *]" + Pattern.quote(version.asset()) + "\r?"))
                throw new UpdateFailure("data");
            found = line.substring(0, 64);
        }
        if (found == null) throw new UpdateFailure("data");
        return found;
    }
}
