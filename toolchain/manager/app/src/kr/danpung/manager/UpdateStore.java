// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 받은 설치 ZIP을 두는 앱 전용 폴더. 확인을 모두 마친 파일만 버전과 지문을 적은 이름으로 남긴다.
 * NEMESIS가 단풍을 업데이트하면서 앱 자료를 지우므로 여기 둔 파일은 다음 설치까지만 남는다.
 * 화면 스레드에서는 list()만 부른다. 나머지는 작업 스레드에서 하나씩 실행한다.
 */
class UpdateStore {
    static final int KEEP = 3;
    /** 남겨 둘 공간. /data가 64 MiB보다 적게 남으면 주행 기록이 멈추고, 68 MiB보다 적으면 오류 기록을 저장하지 않는다. */
    static final long MARGIN = 72 * 1024 * 1024;
    private static final Pattern PARTIAL = Pattern.compile("[0-9a-f]{64}\\.part");
    private static final Pattern NAME = Pattern.compile("([0-9.]{5,11}-r[0-9]{1,3})_([0-9a-f]{64})\\.zip");
    private static final String PART = ".part", INNER = "danpung.zip";
    private final File dir;

    UpdateStore(File dir) { this.dir = dir; }

    /** 안쪽 패키지를 놓은 뒤 DCore가 MARGIN 말고 더 요구하는 공간. 자기 사본 하나와 NEMESIS가 요구하는 세 배, 올림 1 MiB다. */
    static long install(long size) { return 4 * size + 1024 * 1024; }

    /** 시험은 여기를 바꾼다. */
    long free() { return dir.getUsableSpace(); }

    /** 보관한 설치 ZIP 하나. */
    static final class Saved implements Comparable<Saved> {
        final UpdateVersion version;
        final String sha256;
        final File file;

        private Saved(UpdateVersion version, String sha256, File dir) {
            this.version = version;
            this.sha256 = sha256;
            file = new File(dir, version + "_" + sha256 + ".zip");
        }

        @Override public int compareTo(Saved other) { return other.version.compareTo(version); }
    }

    /** 새 버전이 앞에 온다. 이름만 읽으며 내용은 설치 직전에 다시 확인한다. */
    List<Saved> list() {
        List<Saved> out = new ArrayList<Saved>();
        String[] names = dir.list();
        for (String name : names == null ? new String[0] : names) {
            Matcher m = NAME.matcher(name);
            UpdateVersion version = m.matches() ? UpdateVersion.parse(m.group(1)) : null;
            if (version != null) out.add(new Saved(version, m.group(2), dir));
        }
        Collections.sort(out);
        return out;
    }

    /** GitHub에서 받는다. 끊기면 받은 데까지 남겨 두고 다음에 이어 받는다. */
    synchronized Saved download(UpdateHttp http, UpdateCatalog.Release wanted, UpdateWatch watch) throws UpdateFailure {
        UpdateCatalog.Release release = UpdateCatalog.confirm(http, wanted, watch);
        for (Saved saved : list())
            if (saved.sha256.equals(release.sha256) && saved.version.equals(release.version)) return saved;
        prepareFolder(release.sha256 + PART);
        File part = new File(dir, release.sha256 + PART);
        long most = release.size > 0 ? release.size : UpdateCatalog.MAX_ASSET;
        if (part.length() > most) part.delete();
        // 받은 뒤 공간이 모자라 설치하지 못하는 일이 없게 한다. 안쪽 패키지의 크기는 아직 몰라 설치 ZIP의 크기로 어림한다.
        needSpace(most - part.length() + Math.max(UpdatePackage.MAX_PACKAGE, release.size + install(release.size)), part);
        if (!fetch(http, release, part, watch) && !fetch(http, release, part, watch)) throw new UpdateFailure("data");
        return keep(part, release, watch);
    }

    /** part를 끝까지 채운다. 이어 받을 수 없어 part를 지웠으면 false. */
    private boolean fetch(UpdateHttp http, UpdateCatalog.Release release, File part, UpdateWatch watch) throws UpdateFailure {
        MessageDigest digest = UpdatePackage.digest();
        long have = part.length();
        if (have > 0) UpdatePackage.copy(read(part, "write"), null, have, digest, watch);
        if (release.size == 0 || have < release.size) {
            UpdateHttp.Reply reply;
            try {
                reply = http.get(release.url(), have, http.fileMs, watch);
            } catch (UpdateFailure failure) {
                // 서버의 파일이 part보다 짧다.
                if (have == 0 || !"range".equals(failure.word)) throw failure;
                part.delete();
                return false;
            }
            try {
                long total = reply.number("Content-Length");
                if (reply.status == 206) {
                    Matcher range = Pattern.compile("bytes ([0-9]{1,15})-([0-9]{1,15})/([0-9]{1,15})")
                        .matcher(String.valueOf(reply.header("Content-Range")));
                    if (!range.matches() || Long.parseLong(range.group(1)) != have
                            || Long.parseLong(range.group(2)) + 1 != Long.parseLong(range.group(3))) {
                        part.delete();
                        return false;
                    }
                    total = Long.parseLong(range.group(3));
                } else {
                    have = 0;
                    digest = UpdatePackage.digest();
                }
                if (total > UpdateCatalog.MAX_ASSET || release.size > 0 && total >= 0 && total != release.size)
                    throw new UpdateFailure(total > UpdateCatalog.MAX_ASSET ? "size" : "differs");
                receive(reply, part, have, total >= 0 ? total : release.size, digest, watch);
            } finally {
                reply.close();
            }
        }
        if (UpdatePackage.hex(digest).equals(release.sha256)) return true;
        part.delete();
        throw new UpdateFailure("damaged");
    }

    private void receive(UpdateHttp.Reply reply, File part, long have, long total, MessageDigest digest, UpdateWatch watch)
            throws UpdateFailure {
        FileOutputStream out;
        try {
            out = new FileOutputStream(part, have > 0);
        } catch (IOException denied) {
            throw new UpdateFailure("write", denied);
        }
        try {
            byte[] buffer = new byte[65536];
            watch.progress(have, Math.max(total, 0));
            for (int n = reply.read(buffer); n >= 0; n = reply.read(buffer)) {
                have += n;
                if (have > (total > 0 ? total : UpdateCatalog.MAX_ASSET)) throw new UpdateFailure("size");
                digest.update(buffer, 0, n);
                UpdatePackage.write(out, buffer, n);
                watch.progress(have, Math.max(total, 0));
            }
            if (have < total) throw new UpdateFailure("connection");
            UpdatePackage.sync(out);
        } finally {
            UpdatePackage.close(out);
        }
    }

    /** 확인을 마친 part를 보관 이름으로 바꾼다. 확인에 실패한 파일은 지운다. */
    private Saved keep(File part, UpdateCatalog.Release release, UpdateWatch watch) throws UpdateFailure {
        File check = new File(dir, "check" + PART);
        try {
            UpdatePackage.extract(part, check, release.version, watch);
        } catch (UpdateFailure failure) {
            if (!"cancelled".equals(failure.word)) part.delete();
            throw failure;
        } finally {
            check.delete();
        }
        Saved saved = new Saved(release.version, release.sha256, dir);
        move(part, saved.file);
        List<Saved> all = list();
        for (int i = all.size() - 1; i >= 0 && all.size() > KEEP; i--)
            if (!all.get(i).file.equals(saved.file)) all.remove(i).file.delete();
        return saved;
    }

    /**
     * 설치 직전에 부른다. 지금 차량에서 고를 수 있는 버전인지 확인한 뒤 보관한 파일을 처음부터 다시 확인하고, 안쪽 패키지를
     * danpung.zip으로 놓는다. current, nemesis, registered는 UpdateOffer.of()와 같다.
     * DCore의 답을 받을 때까지 이 파일을 건드리지 않고, 받은 뒤 clearPackage()로 지운다.
     */
    synchronized UpdatePackage prepare(Saved saved, UpdateVersion current, String nemesis, boolean registered, UpdateWatch watch)
            throws UpdateFailure {
        prepareFolder(null);
        String refuse = UpdateOffer.of(saved.version, current, nemesis, registered).refuse;
        if (refuse != null) throw new UpdateFailure(refuse);
        needSpace(UpdatePackage.MAX_PACKAGE, saved.file);
        MessageDigest digest = UpdatePackage.digest();
        UpdatePackage.copy(read(saved.file, "damaged"), null, UpdateCatalog.MAX_ASSET, digest, watch);
        if (!UpdatePackage.hex(digest).equals(saved.sha256)) {
            saved.file.delete();
            throw new UpdateFailure("damaged");
        }
        File part = new File(dir, INNER + PART);
        UpdatePackage found = UpdatePackage.extract(saved.file, part, saved.version, watch);
        try {
            needSpace(install(part.length()), saved.file);
        } catch (UpdateFailure full) {
            part.delete();
            throw full;
        }
        move(part, new File(dir, INNER));
        return found;
    }

    synchronized void clearPackage() { new File(dir, INNER).delete(); }

    /** 폴더를 만들고 쓰다 만 파일과 지난 패키지를 지운다. 이어 받을 파일은 남기되, 받기를 시작할 때는 keep 하나만 남긴다. */
    private void prepareFolder(String keep) throws UpdateFailure {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new UpdateFailure("write");
        String[] names = dir.list();
        for (String name : names == null ? new String[0] : names)
            if (name.equals(INNER) || name.endsWith(PART) && !(keep == null ? PARTIAL.matcher(name).matches() : name.equals(keep)))
                new File(dir, name).delete();
    }

    /** 모자라면 이어 받을 파일과 낮은 버전부터 지운다. 다 지워도 모자라면 아무것도 지우지 않는다. keep은 남긴다. */
    private void needSpace(long bytes, File keep) throws UpdateFailure {
        long missing = bytes + MARGIN - free();
        List<File> spare = new ArrayList<File>();
        String[] names = dir.list();
        for (String name : names == null ? new String[0] : names)
            if (PARTIAL.matcher(name).matches()) spare.add(new File(dir, name));
        List<Saved> saved = list();
        for (int i = saved.size() - 1; i >= 0; i--) spare.add(saved.get(i).file);
        spare.remove(keep);
        long possible = 0;
        for (File file : spare) possible += file.length();
        if (missing > possible) throw new UpdateFailure("space");
        for (File file : spare) {
            if (missing <= 0) return;
            missing -= file.length();
            file.delete();
        }
    }

    private static FileInputStream read(File file, String word) throws UpdateFailure {
        try {
            return new FileInputStream(file);
        } catch (IOException missing) {
            throw new UpdateFailure(word, missing);
        }
    }

    private static void move(File from, File to) throws UpdateFailure {
        if (to.exists() && !to.delete() || !from.renameTo(to)) throw new UpdateFailure("write");
    }
}
