// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 설치 ZIP에서 꺼낸 NEMESIS 패키지. 바깥 ZIP의 구성, BUILD_RECEIPT.json, 안쪽 패키지의 이름과 버전이 모두 맞아야 만들어진다.
 * 파일이 온전하고 단풍 정식 Native 설치본의 형식을 갖췄다는 뜻이며 누가 만들었는지는 증명하지 않는다.
 */
final class UpdatePackage {
    static final long MAX_PACKAGE = 16 * 1024 * 1024;
    private static final int MAX_TEXT = 256 * 1024, MAX_ENTRIES = 1000;
    private static final String PACKAGE = "packages/danpung.zip", RECEIPT = "BUILD_RECEIPT.json", NEMESIS = "NEMESIS.data";

    final UpdateVersion version;
    /** 안쪽 패키지의 SHA-256. DCore가 자기 사본을 이 값과 다시 대조한다. */
    final String sha256;

    private UpdatePackage(UpdateVersion version, String sha256) {
        this.version = version;
        this.sha256 = sha256;
    }

    /** outer를 확인하면서 안쪽 패키지를 inner에 쓴다. 버전이 expected와 다르거나 확인에 실패하면 inner를 남기지 않는다. */
    static UpdatePackage extract(File outer, File inner, UpdateVersion expected, UpdateWatch watch) throws UpdateFailure {
        boolean done = false;
        try {
            UpdatePackage found = read(outer, inner, expected, watch);
            done = true;
            return found;
        } finally {
            if (!done) inner.delete();
        }
    }

    private static UpdatePackage read(File outer, File inner, UpdateVersion expected, UpdateWatch watch) throws UpdateFailure {
        ZipFile zip = open(outer);
        UpdateVersion version;
        String sha256;
        try {
            if (!names(zip, 3).equals(new HashSet<String>(Arrays.asList(PACKAGE, RECEIPT, NEMESIS)))) throw wrong();
            Object parsed = UpdateJson.parse(text(zip, RECEIPT));
            if (!(parsed instanceof Map)) throw wrong();
            Map<?, ?> receipt = (Map<?, ?>) parsed;
            Object name = receipt.get("version"), digest = receipt.get("package_sha256");
            version = name instanceof String ? UpdateVersion.parse((String) name) : null;
            if (version == null || !version.equals(expected)
                    || !("danpung-" + version).equals(receipt.get("label"))
                    || !"native".equals(receipt.get("package_variant"))
                    || !"official-release".equals(receipt.get("build_tier"))
                    || receipt.containsKey("test_build") || receipt.containsKey("native_test")
                    || !(digest instanceof String) || !((String) digest).matches("[0-9a-f]{64}")) throw wrong();
            FileOutputStream out = create(inner);
            try {
                MessageDigest hash = digest();
                copy(stream(zip, PACKAGE), out, MAX_PACKAGE, hash, watch);
                sync(out);
                sha256 = hex(hash);
            } finally {
                close(out);
            }
            if (!sha256.equals(digest)) throw new UpdateFailure("damaged");
        } finally {
            close(zip);
        }
        zip = open(inner);
        try {
            int descriptors = 0;
            // NEMESIS는 대소문자와 폴더를 가리지 않고 NEMESIS.data를 찾는다. 둘 이상이면 어느 것을 읽을지 알 수 없다.
            for (String name : names(zip, MAX_ENTRIES)) {
                if (name.indexOf('\0') >= 0) throw wrong();   // NEMESIS는 여기서 이름을 자른다.
                if (name.substring(name.lastIndexOf('/') + 1).equalsIgnoreCase(NEMESIS)) descriptors++;
            }
            if (descriptors != 1 || !describes(text(zip, NEMESIS), version)) throw wrong();
        } finally {
            close(zip);
        }
        return new UpdatePackage(version, sha256);
    }

    private static UpdateFailure wrong() { return new UpdateFailure("package"); }

    /**
     * 첫 구역의 id와 package-version이 맞는지. 같은 이름이 두 번 나오면 거절한다. NEMESIS는 줄바꿈 없는 CR에서도 줄을 나누고, 따옴표로
     * 시작하는 값은 여러 줄로 읽으며, 긴 이름은 자른다. 여기서 읽은 값과 달라질 수 있는 이런 표기는 모두 거절한다. 마지막 확인은
     * DCore가 nemesis pkg-info로 한다.
     */
    static boolean describes(String text, UpdateVersion version) {
        int id = 0, number = 0;
        boolean header = false;
        for (String raw : text.replace("\r\n", "\n").split("\n")) {
            for (int i = 0; i < raw.length(); i++) if (raw.charAt(i) < ' ' && raw.charAt(i) != '\t') return false;
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue;
            if (line.startsWith("[")) {
                if (header) break;
                if (!"[nemesis]".equals(line)) return false;
                header = true;
                continue;
            }
            int eq = line.indexOf('=');
            if (!header || eq < 0) return false;
            String key = line.substring(0, eq).trim(), value = line.substring(eq + 1).trim();
            if (!key.matches("[A-Za-z0-9._-]{1,64}") || value.startsWith("\"")) return false;
            if ("id".equals(key)) id += "danpung".equals(value) ? 1 : 2;
            if ("package-version".equals(key)) number += version.packageVersion().equals(value) ? 1 : 2;
        }
        return header && id == 1 && number == 1;
    }

    private static ZipFile open(File file) throws UpdateFailure {
        try {
            return new ZipFile(file);
        } catch (IOException broken) {
            throw new UpdateFailure("damaged", broken);
        }
    }

    /** 중복이 없는 이름 목록. limit보다 많으면 단풍 설치 파일이 아니다. */
    private static Set<String> names(ZipFile zip, int limit) throws UpdateFailure {
        Set<String> out = new HashSet<String>();
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements())
            if (!out.add(entries.nextElement().getName()) || out.size() > limit) throw wrong();
        return out;
    }

    private static InputStream stream(ZipFile zip, String name) throws UpdateFailure {
        try {
            ZipEntry entry = zip.getEntry(name);
            InputStream in = entry == null ? null : zip.getInputStream(entry);
            if (in == null) throw wrong();
            return in;
        } catch (IOException broken) {
            throw new UpdateFailure("damaged", broken);
        }
    }

    private static String text(ZipFile zip, String name) throws UpdateFailure {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        copy(stream(zip, name), out, MAX_TEXT, null, new UpdateWatch());
        try {
            return out.toString("UTF-8");
        } catch (IOException impossible) {
            throw new UpdateFailure("damaged", impossible);
        }
    }

    static MessageDigest digest() throws UpdateFailure {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new UpdateFailure("damaged", impossible);
        }
    }

    /** limit까지만 옮기며 digest에 더하고 in을 닫는다. ZIP에 적힌 크기는 믿지 않는다. out과 digest는 null일 수 있다. */
    static void copy(InputStream in, OutputStream out, long limit, MessageDigest digest, UpdateWatch watch)
            throws UpdateFailure {
        byte[] buffer = new byte[65536];
        long total = 0;
        try {
            while (true) {
                watch.check();
                int n;
                try {
                    n = in.read(buffer);
                } catch (IOException broken) {
                    throw new UpdateFailure("damaged", broken);
                }
                if (n < 0) return;
                total += n;
                if (total > limit) throw new UpdateFailure("size");
                if (digest != null) digest.update(buffer, 0, n);
                if (out != null) write(out, buffer, n);
            }
        } finally {
            close(in);
        }
    }

    /** 계산을 끝내고 16진수로 바꾼다. digest는 처음 상태로 돌아간다. */
    static String hex(MessageDigest digest) {
        StringBuilder out = new StringBuilder();
        for (byte b : digest.digest()) out.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
        return out.toString();
    }

    static FileOutputStream create(File file) throws UpdateFailure {
        try {
            return new FileOutputStream(file);
        } catch (IOException denied) {
            throw new UpdateFailure("write", denied);
        }
    }

    static void write(OutputStream out, byte[] buffer, int n) throws UpdateFailure {
        try {
            out.write(buffer, 0, n);
        } catch (IOException full) {
            throw new UpdateFailure("write", full);
        }
    }

    static void sync(FileOutputStream out) throws UpdateFailure {
        try {
            out.getFD().sync();
        } catch (IOException failed) {
            throw new UpdateFailure("write", failed);
        }
    }

    static void close(java.io.Closeable file) {
        try {
            file.close();
        } catch (IOException ignored) {
            // 읽기는 끝났고 쓰기는 sync()가 확인했다.
        }
    }

    // API 18의 ZipFile은 Closeable이 아니다.
    private static void close(ZipFile zip) {
        try {
            zip.close();
        } catch (IOException ignored) {
            // 읽기는 끝났다.
        }
    }
}
