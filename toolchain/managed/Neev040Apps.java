package porter;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import org.jf.dexlib2.iface.DexFile;

/** tools/port_neev040_apps.py 전용 호스트 도구. 기기 포터와 기존 팩은 변경하지 않는다. */
public final class Neev040Apps {
    private static final String[] SMALI_DEBUG_PREFIXES = {
        ".line ", ".local ", ".end local", ".restart local", ".prologue", ".param ", ".source "
    };

    private static final String[] AUDIT_CLINIT_CLASSES = {
        "Lcom/google/android/projection/protocol/GalReceiver;",
        "Lcom/google/android/projection/protocol/UsbTransport;",
        "Lcom/google/android/projection/protocol/WifiTransport;",
        "Lcom/daudio/app/dipo/telechips/CarPlayService;"
    };

    private static DexFile deodex(File system, String app) throws Exception {
        return Dex.deodexDex(new File(system, "app/" + app + ".odex"),
                Arrays.asList(new File(system, "framework").toString(), new File(system, "app").toString()));
    }

    private static int compareReadTreePaths(String a, String b) {
        String[] sa = a.split("/");
        String[] sb = b.split("/");
        int n = Math.min(sa.length, sb.length);
        for (int i = 0; i < n; i++) {
            int cmp = sa[i].compareTo(sb[i]);
            if (cmp != 0) return cmp;
        }
        return Integer.compare(sa.length, sb.length);
    }

    private static Map<String, String> sortReadTreeOrder(Map<String, String> in) {
        List<String> keys = new ArrayList<>(in.keySet());
        keys.sort(Neev040Apps::compareReadTreePaths);
        Map<String, String> out = new LinkedHashMap<>(keys.size());
        for (String k : keys) {
            out.put(k, in.get(k));
        }
        return out;
    }

    private static void writeTreeParallel(File root, Map<String, String> files) throws Exception {
        if (files.isEmpty()) {
            return;
        }
        Set<File> parents = new HashSet<>();
        for (String rel : files.keySet()) {
            File p = new File(root, rel).getParentFile();
            if (p != null) {
                parents.add(p);
            }
        }
        for (File p : parents) {
            p.mkdirs();
        }
        int threads = Math.max(1, Math.min(16, Runtime.getRuntime().availableProcessors()));
        if (threads <= 1 || files.size() <= 16) {
            for (Map.Entry<String, String> e : files.entrySet()) {
                Py.writeText(new File(root, e.getKey()), e.getValue());
            }
            return;
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Void>> tasks = new ArrayList<>(files.size());
            for (final Map.Entry<String, String> e : files.entrySet()) {
                tasks.add(() -> {
                    Py.writeText(new File(root, e.getKey()), e.getValue());
                    return null;
                });
            }
            for (Future<Void> f : pool.invokeAll(tasks)) {
                f.get();
            }
        } catch (ExecutionException ex) {
            Throwable c = ex.getCause();
            if (c instanceof Exception) throw (Exception) c;
            throw new IOException(c);
        } finally {
            pool.shutdownNow();
        }
    }

    private static Map<String, String> readTreeParallel(File root) throws Exception {
        if (!root.isDirectory()) {
            return new LinkedHashMap<>();
        }
        final Path base = root.toPath();
        final List<String> rels = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(base)) {
            walk.filter(Files::isRegularFile).forEach(p -> {
                String rel = base.relativize(p).toString().replace('\\', '/');
                if (rel.endsWith(".smali")) {
                    rels.add(rel);
                }
            });
        }
        Collections.sort(rels);
        int threads = Math.max(1, Math.min(16, Runtime.getRuntime().availableProcessors()));
        Map<String, String> out = new LinkedHashMap<>(rels.size());
        if (threads <= 1 || rels.size() <= 16) {
            for (String rel : rels) {
                out.put(rel, Py.readText(new File(root, rel)));
            }
            return out;
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<String>> tasks = new ArrayList<>(rels.size());
            for (final String rel : rels) {
                tasks.add(() -> Py.readText(new File(root, rel)));
            }
            List<Future<String>> futures = pool.invokeAll(tasks);
            for (int i = 0; i < rels.size(); i++) {
                out.put(rels.get(i), futures.get(i).get());
            }
            return out;
        } catch (ExecutionException ex) {
            Throwable c = ex.getCause();
            if (c instanceof Exception) throw (Exception) c;
            throw new IOException(c);
        } finally {
            pool.shutdownNow();
        }
    }

    // 역변환 뒤 정변환하는 과정에서 새 순정 코드의 참조가 다른 클래스로 바뀌면 거부한다.
    private static void checkRoundTrip(Map<String, Smali.Cls> original, Port.Result result, Names names) {
        Map<String, Smali.Cls> after = Smali.fromTexts(result.files);
        for (Map.Entry<String, Smali.Cls> entry : original.entrySet()) {
            String id = entry.getKey();
            if (entry.getValue().text().equals(after.get(id).text())) continue;
            Map<String, List<String>> methods = after.get(id).methods();
            for (Map.Entry<String, List<String>> method : entry.getValue().methods().entrySet()) {
                List<String> body = method.getValue();
                if (body.equals(methods.get(method.getKey()))) continue;
                String ref = Names.get(names.rcls, id);
                List<String> back = names.segTo(ref, names.segTo(id, body, true), false);
                if (!Smali.canon(body).equals(Smali.canon(back)))
                    throw new IllegalStateException("순정 참조 변환 실패 " + id + method.getKey());
            }
        }
    }

    private static boolean isDebugPrefix(String line) {
        for (String p : SMALI_DEBUG_PREFIXES) {
            if (line.startsWith(p)) return true;
        }
        return false;
    }

    private static Map<String, Map<String, String>> methodsByClass(Map<String, String> tree) {
        Map<String, Map<String, String>> out = new HashMap<>(tree.size());
        for (String text : tree.values()) {
            String cleaned = Main.CONST_NOTE.matcher(text).replaceAll("$1");
            String clsDesc = null;
            Map<String, String> methods = new HashMap<>();
            String curSig = null;
            StringBuilder cur = null;
            int len = cleaned.length();
            int pos = 0;
            while (pos <= len) {
                int nl = cleaned.indexOf('\n', pos);
                String raw = nl < 0 ? cleaned.substring(pos) : cleaned.substring(pos, nl);
                pos = nl < 0 ? len + 1 : nl + 1;
                String s = raw.trim();
                if (s.isEmpty() || s.charAt(0) == '#' || isDebugPrefix(s)) continue;
                if (clsDesc == null && s.startsWith(".class ")) {
                    int sp = s.lastIndexOf(' ');
                    clsDesc = sp >= 0 ? s.substring(sp + 1) : s;
                    continue;
                }
                if (s.startsWith(".method ")) {
                    int sp = s.lastIndexOf(' ');
                    curSig = sp >= 0 ? s.substring(sp + 1) : s;
                    cur = new StringBuilder(s);
                } else if (".end method".equals(s) && curSig != null) {
                    cur.append('\n').append(s);
                    methods.put(curSig, cur.toString());
                    curSig = null;
                    cur = null;
                } else if (curSig != null) {
                    cur.append('\n').append(s);
                }
            }
            if (clsDesc != null) {
                out.put(clsDesc, methods);
            }
        }
        return out;
    }

    private static String jsonEscape(String s) {
        StringBuilder b = new StringBuilder(s.length() + 2);
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                b.append('\\').append(c);
            } else if (c == '\n') {
                b.append("\\n");
            } else if (c == '\r') {
                b.append("\\r");
            } else if (c == '\t') {
                b.append("\\t");
            } else {
                b.append(c);
            }
        }
        b.append('"');
        return b.toString();
    }

    private static void appendJsonStringArray(StringBuilder sb, Iterable<String> items) {
        sb.append('[');
        int i = 0;
        for (String s : items) {
            if (i++ > 0) sb.append(", ");
            sb.append(jsonEscape(s));
        }
        sb.append(']');
    }

    private static void runPackFp(String[] args) throws Exception {
        if (args.length < 4) {
            throw new IllegalArgumentException("usage: Neev040Apps pack-fp <stock_dir> <pack_dir> <app>=<dex>...");
        }
        File stockDir = new File(args[1]);
        File packDir = new File(args[2]);
        File fwDir = new File(stockDir, "framework");
        File appDir = new File(stockDir, "app");
        List<String> dirs = Arrays.asList(fwDir.toString(), appDir.toString());
        new File(packDir, "fp").mkdirs();
        new File(packDir, "delta").mkdirs();
        new File(packDir, "ref").mkdirs();

        int appCount = args.length - 3;
        ExecutorService appPool = Executors.newFixedThreadPool(Math.min(appCount, 3));
        try {
            List<Callable<Void>> tasks = new ArrayList<>(appCount);
            for (int i = 3; i < args.length; i++) {
                final String spec = args[i];
                tasks.add(() -> {
                    int eq = spec.indexOf('=');
                    if (eq <= 0) throw new IllegalArgumentException("bad app=dex: " + spec);
                    final String app = spec.substring(0, eq);
                    final File patchedDex = new File(spec.substring(eq + 1));
                    final File stockOdex = new File(appDir, app + ".odex");
                    final File stockApk = new File(appDir, app + ".apk");

                    ExecutorService pairPool = Executors.newFixedThreadPool(2);
                    Map<String, String> rt;
                    Map<String, String> p;
                    try {
                        Future<Map<String, String>> fStock = pairPool.submit(() ->
                                Dex.text(Dex.deodexDex(stockOdex, dirs)));
                        Future<Map<String, String>> fPatched = pairPool.submit(() ->
                                sortReadTreeOrder(Dex.disassemble(Py.readBytes(patchedDex), 17)));
                        try {
                            rt = fStock.get();
                            p = fPatched.get();
                        } catch (ExecutionException ex) {
                            Throwable c = ex.getCause();
                            if (c instanceof Exception) throw (Exception) c;
                            throw new IOException(c);
                        }
                    } finally {
                        pairPool.shutdownNow();
                    }

                    if (!p.keySet().containsAll(rt.keySet())) {
                        throw new IOException(app + ": patched tree drops stock classes");
                    }
                    StringBuilder resBuf = new StringBuilder();
                    for (Map.Entry<String, String> e : Arsc.resIds(stockApk).entrySet()) {
                        resBuf.append(e.getKey()).append(' ').append(e.getValue()).append('\n');
                    }
                    Py.writeText(new File(packDir, "ref/" + app + ".res"), resBuf.toString());
                    Fp.write(packDir, app, rt, p);
                    return null;
                });
            }
            try {
                for (Future<Void> f : appPool.invokeAll(tasks)) {
                    f.get();
                }
            } catch (ExecutionException ex) {
                Throwable c = ex.getCause();
                if (c instanceof Exception) throw (Exception) c;
                throw new IOException(c);
            }
        } finally {
            appPool.shutdownNow();
        }
    }

    private static void runDiffMethods(String[] args) throws Exception {
        if (args.length < 4) {
            throw new IllegalArgumentException("usage: Neev040Apps diff-methods <stock_dir> <out_json> <app>=<dex>...");
        }
        File stockDir = new File(args[1]);
        File outJson = new File(args[2]);
        List<String> dirs = Arrays.asList(
                new File(stockDir, "framework").toString(),
                new File(stockDir, "app").toString());
        int appCount = args.length - 3;
        ExecutorService appPool = Executors.newFixedThreadPool(Math.min(appCount, 4));
        Map<String, Map<String, Set<String>>> allDiffs = new LinkedHashMap<>();
        try {
            List<String> appOrder = new ArrayList<>(appCount);
            List<Callable<Map.Entry<String, Map<String, Set<String>>>>> tasks = new ArrayList<>(appCount);
            for (int i = 3; i < args.length; i++) {
                int eq = args[i].indexOf('=');
                if (eq <= 0) throw new IllegalArgumentException("bad app=dex: " + args[i]);
                final String app = args[i].substring(0, eq);
                final File dexFile = new File(args[i].substring(eq + 1));
                final File stockOdex = new File(stockDir, "app/" + app + ".odex");
                appOrder.add(app);
                tasks.add(() -> {
                    ExecutorService pairPool = Executors.newFixedThreadPool(2);
                    Map<String, Map<String, String>> stockMethods;
                    Map<String, Map<String, String>> rebuiltMethods;
                    try {
                        Future<Map<String, Map<String, String>>> fStock = pairPool.submit(
                                () -> methodsByClass(Dex.text(Dex.deodexDex(stockOdex, dirs))));
                        Future<Map<String, Map<String, String>>> fRebuilt = pairPool.submit(
                                () -> methodsByClass(Dex.disassemble(Py.readBytes(dexFile), 17)));
                        stockMethods = fStock.get();
                        rebuiltMethods = fRebuilt.get();
                    } catch (ExecutionException ex) {
                        Throwable c = ex.getCause();
                        if (c instanceof Exception) throw (Exception) c;
                        throw new IOException(c);
                    } finally {
                        pairPool.shutdownNow();
                    }
                    Map<String, Set<String>> diff = new TreeMap<>();
                    for (Map.Entry<String, Map<String, String>> e : rebuiltMethods.entrySet()) {
                        String clsDesc = e.getKey();
                        Map<String, String> baseM = stockMethods.get(clsDesc);
                        for (Map.Entry<String, String> m : e.getValue().entrySet()) {
                            if (baseM == null || !m.getValue().equals(baseM.get(m.getKey()))) {
                                diff.computeIfAbsent(clsDesc, k -> new TreeSet<>()).add(m.getKey());
                            }
                        }
                    }
                    return new java.util.AbstractMap.SimpleImmutableEntry<>(app, diff);
                });
            }
            Map<String, Map<String, Set<String>>> unordered = new HashMap<>(appCount);
            try {
                for (Future<Map.Entry<String, Map<String, Set<String>>>> f : appPool.invokeAll(tasks)) {
                    Map.Entry<String, Map<String, Set<String>>> entry = f.get();
                    unordered.put(entry.getKey(), entry.getValue());
                }
            } catch (ExecutionException ex) {
                Throwable c = ex.getCause();
                if (c instanceof Exception) throw (Exception) c;
                throw new IOException(c);
            }
            for (String app : appOrder) {
                allDiffs.put(app, unordered.get(app));
            }
        } finally {
            appPool.shutdownNow();
        }
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        int ai = 0;
        for (Map.Entry<String, Map<String, Set<String>>> ae : allDiffs.entrySet()) {
            if (ai++ > 0) sb.append(",\n");
            sb.append("  ").append(jsonEscape(ae.getKey())).append(": {\n");
            int ci = 0;
            for (Map.Entry<String, Set<String>> ce : ae.getValue().entrySet()) {
                if (ci++ > 0) sb.append(",\n");
                sb.append("    ").append(jsonEscape(ce.getKey())).append(": ");
                appendJsonStringArray(sb, ce.getValue());
            }
            sb.append("\n  }");
        }
        sb.append("\n}\n");
        if (outJson.getParentFile() != null) {
            outJson.getParentFile().mkdirs();
        }
        Py.writeBytes(outJson, sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** 두 DEX의 정규화한 smali를 클래스 파일마다 비교해, 한쪽에만 있거나 내용이 다른 경로를 앱별로 적는다. */
    private static void runDiffTrees(String[] args) throws Exception {
        if (args.length < 5 || args.length % 3 != 2) {
            throw new IllegalArgumentException("usage: Neev040Apps diff-trees <out_json> (<app> <got.dex> <expected.dex>)...");
        }
        StringBuilder sb = new StringBuilder("{");
        for (int i = 2; i < args.length; i += 3) {
            Map<String, String> got = Dex.disassemble(Py.readBytes(new File(args[i + 1])), 17);
            Map<String, String> expected = Dex.disassemble(Py.readBytes(new File(args[i + 2])), 17);
            Set<String> paths = new TreeSet<>(got.keySet());
            paths.addAll(expected.keySet());
            List<String> differing = new ArrayList<>();
            for (String path : paths) {
                String a = got.get(path), b = expected.get(path);
                if (a == null || b == null || !(a.equals(b) || canonLines(a).equals(canonLines(b)))) differing.add(path);
            }
            if (i > 2) sb.append(",");
            sb.append("\n  ").append(jsonEscape(args[i])).append(": ");
            appendJsonStringArray(sb, differing);
        }
        Py.writeText(new File(args[1]), sb.append("\n}\n").toString());
    }

    private static List<String> canonLines(String text) {
        return Smali.canon(Arrays.asList(Main.CONST_NOTE.matcher(text).replaceAll("$1").split("\n", -1)));
    }

    private static Map<String, String> filterPaths(Map<String, String> files, Set<String> exact, String... prefixes) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : files.entrySet()) {
            String k = e.getKey();
            if (exact.contains(k)) {
                out.put(k, e.getValue());
                continue;
            }
            for (String p : prefixes) {
                if (k.startsWith(p)) {
                    out.put(k, e.getValue());
                    break;
                }
            }
        }
        return out;
    }

    private static void writeSessionAudit(File outJson, Map<String, String> targetText, Map<String, String> finalText)
            throws IOException {
        Map<String, Map<String, String>> oldMethods = methodsByClass(targetText);
        Map<String, Map<String, String>> newMethods = methodsByClass(finalText);
        Set<String> actualChanged = new TreeSet<>();
        List<String> droppedMethods = new ArrayList<>();
        Map<String, Set<String>> diff = new TreeMap<>();
        for (Map.Entry<String, Map<String, String>> e : oldMethods.entrySet()) {
            String clsDesc = e.getKey();
            String path = clsDesc.substring(1, clsDesc.length() - 1) + ".smali";
            String beforeRaw = targetText.get(path);
            String afterRaw = finalText.get(path);
            if (beforeRaw == null || afterRaw == null || !beforeRaw.equals(afterRaw)) {
                actualChanged.add(clsDesc);
            }
            Map<String, String> beforeM = e.getValue();
            Map<String, String> afterM = newMethods.get(clsDesc);
            if (afterM == null || !afterM.keySet().containsAll(beforeM.keySet())) {
                droppedMethods.add(clsDesc);
                continue;
            }
            for (Map.Entry<String, String> m : afterM.entrySet()) {
                if (!m.getValue().equals(beforeM.get(m.getKey()))) {
                    diff.computeIfAbsent(clsDesc, k -> new TreeSet<>()).add(m.getKey());
                }
            }
        }
        Set<String> addedClasses = new TreeSet<>(newMethods.keySet());
        addedClasses.removeAll(oldMethods.keySet());
        Set<String> droppedClasses = new TreeSet<>(oldMethods.keySet());
        droppedClasses.removeAll(newMethods.keySet());

        Map<String, String> clinits = new TreeMap<>();
        for (String clsDesc : AUDIT_CLINIT_CLASSES) {
            Map<String, String> m = newMethods.get(clsDesc);
            if (m != null && m.containsKey("<clinit>()V")) {
                clinits.put(clsDesc, m.get("<clinit>()V"));
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"stock_count\": ").append(oldMethods.size()).append(",\n");
        sb.append("  \"actual\": ");
        appendJsonStringArray(sb, actualChanged);
        sb.append(",\n  \"added\": ");
        appendJsonStringArray(sb, addedClasses);
        sb.append(",\n  \"dropped_classes\": ");
        appendJsonStringArray(sb, droppedClasses);
        sb.append(",\n  \"dropped_methods\": ");
        appendJsonStringArray(sb, droppedMethods);
        sb.append(",\n  \"diff\": {\n");
        int ci = 0;
        for (Map.Entry<String, Set<String>> ce : diff.entrySet()) {
            if (ci++ > 0) sb.append(",\n");
            sb.append("    ").append(jsonEscape(ce.getKey())).append(": ");
            appendJsonStringArray(sb, ce.getValue());
        }
        sb.append("\n  },\n  \"clinits\": {\n");
        int ki = 0;
        for (Map.Entry<String, String> ke : clinits.entrySet()) {
            if (ki++ > 0) sb.append(",\n");
            sb.append("    ").append(jsonEscape(ke.getKey())).append(": ").append(jsonEscape(ke.getValue()));
        }
        sb.append("\n  }\n}\n");
        Py.writeBytes(outJson, sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void runSession(String app, File old, File system, File pack, File work) throws Exception {
        PrintStream proto = new PrintStream(new FileOutputStream(java.io.FileDescriptor.out), false, "UTF-8");
        System.setOut(System.err);
        work.mkdirs();
        Map<String, String> fpRaw = Main.unzipTree(new File(pack, "fp/" + app + ".zip"));
        Map<String, Smali.Cls> fp = Smali.fromTexts(fpRaw);
        Fp.Delta delta = Fp.read(new File(pack, "delta/" + app + ".delta"));
        DexFile targetDeo = null;
        Map<String, String> targetText = null;
        Map<String, Smali.Cls> targetOriginal = null;
        Map<String, String> plannedFiles = null;
        Map<String, String> res = null;

        Set<String> stockNeed = new HashSet<>();
        if ("HKMC_DiPO".equals(app)) {
            stockNeed.add("com/daudio/app/dipo/service/DipoService.smali");
            stockNeed.add("com/daudio/app/dipo/service/w.smali");
            stockNeed.add("com/daudio/app/dipo/service/t.smali");
        } else if ("Bluetooth".equals(app)) {
            stockNeed.add("com/broadcom/bt/service/btcmservice/t.smali");
        } else if ("HKMC_GPM".equals(app)) {
            stockNeed.add("com/google/android/projection/service/GalReceiverService.smali");
        }

        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String line; (line = in.readLine()) != null; ) {
            String cmd = line.trim();
            if (cmd.isEmpty()) continue;
            if ("quit".equals(cmd)) {
                proto.print("OK\n");
                proto.flush();
                return;
            }
            if ("prepare".equals(cmd)) {
                // V039 기준 deodex와 V040 대상 deodex는 완전히 독립적이므로 동시에 실행한다.
                ExecutorService pairPool = Executors.newFixedThreadPool(2);
                Map<String, String> stock;
                try {
                    Future<Map<String, String>> fOld = pairPool.submit(() -> Dex.text(deodex(old, app)));
                    Future<DexFile> fNew = pairPool.submit(() -> deodex(system, app));
                    stock = fOld.get();
                    targetDeo = fNew.get();
                } catch (ExecutionException ex) {
                    Throwable c = ex.getCause();
                    if (c instanceof Exception) throw (Exception) c;
                    throw new IOException(c);
                } finally {
                    pairPool.shutdownNow();
                }
                Port.Result ref = Fp.port(fp, delta, Smali.fromTexts(stock),
                        Collections.emptyMap(), new Names(null, null, null));
                if (!ref.conflicts.isEmpty()) throw new IllegalStateException(ref.conflicts.toString());
                writeTreeParallel(new File(work, "stock"), filterPaths(stock, stockNeed));
                writeTreeParallel(new File(work, "patch"), filterPaths(ref.files, stockNeed));
                targetText = Dex.text(targetDeo);
                if ("HKMC_DiPO".equals(app)) {
                    writeTreeParallel(new File(work, "target"),
                            filterPaths(targetText, Collections.emptySet(), "com/daudio/app/dipo/"));
                } else if ("Bluetooth".equals(app)) {
                    writeTreeParallel(new File(work, "target"),
                            filterPaths(targetText, Collections.singleton("com/mnsoft/navi/b.smali")));
                } else if ("HKMC_GPM".equals(app)) {
                    writeTreeParallel(new File(work, "target"), filterPaths(targetText, stockNeed));
                }
                File namesCache = Main.cacheFile(app, fpRaw, targetText);
                Map<String, String> learnedCls = new LinkedHashMap<>();
                Map<String, String> learnedMem = new LinkedHashMap<>();
                if (namesCache == null || !Main.loadNames(namesCache, learnedCls, learnedMem)) {
                    Learn learn = new Learn(fp, Fp.learnTree(targetText));
                    learn.run();
                    learnedCls = learn.clsMap();
                    learnedMem = learn.memMap();
                    if (namesCache != null) {
                        Main.saveNames(namesCache, learnedCls, learnedMem);
                    }
                }
                Main.saveNames(new File(work, "auto.names"), learnedCls, learnedMem);
            } else if ("probe".equals(cmd) || "patch".equals(cmd)) {
                if (targetText == null) {
                    targetText = readTreeParallel(new File(work, "target"));
                }
                if (targetOriginal == null) {
                    targetOriginal = Smali.fromTexts(targetText);
                }
                if (res == null) {
                    res = Main.refRes(pack, app, new File(system, "app/" + app + ".apk"));
                }
                Map<String, String> cls = new LinkedHashMap<>(), mem = new LinkedHashMap<>();
                if (!Main.loadNames(new File(work, "map.names"), cls, mem))
                    throw new IllegalStateException("이름 대응표 누락");
                Names names = new Names(cls, mem, res);
                // Fp.port mutates only the classes targeted by delta.classes; shallow-copy targetOriginal
                // and re-parse only those ~5 classes instead of re-parsing the full 2,500-class tree.
                Map<String, Smali.Cls> mutableTarget = new LinkedHashMap<>(targetOriginal);
                for (Fp.DCls dc : delta.classes) {
                    if (dc.text != null) continue;
                    String tname = Names.get(cls, dc.name);
                    Smali.Cls orig = targetOriginal.get(tname);
                    if (orig != null) {
                        String rawText = targetText.get(orig.path);
                        if (rawText != null) {
                            mutableTarget.put(tname, new Smali.Cls(orig.path, rawText));
                        }
                    }
                }
                Port.Result result = Fp.port(fp, delta, mutableTarget,
                        Port.loadOverrides(new File(work, "overrides")), names);
                if ("probe".equals(cmd)) {
                    for (String[] issue : result.issues) {
                        if (!issue[0].equals("body")) throw new IllegalStateException(result.conflicts.toString());
                        String id = issue[3], key = Smali.msig(issue[4]);
                        List<String> body = names.segTo(id, targetOriginal.get(id).methods().get(key), true);
                        Py.writeText(new File(work, Port.bodyHash(body) + ".body"), String.join("\n", body) + "\n");
                    }
                } else {
                    if (!result.conflicts.isEmpty())
                        throw new IllegalStateException(result.conflicts.toString());
                    List<String> differing = Fp.refCheck(fp, delta, Fp.checkTree(fp, delta, targetOriginal, cls),
                            new Names(cls, mem, res));
                    Set<String> expected = new HashSet<>();
                    if (app.equals("HKMC_DiPO")) {
                        expected.add("Lcom/daudio/app/dipo/service/DipoService;->A(Z)V differs");
                        expected.add("Lcom/daudio/app/dipo/service/w;->R:Lcom/daudio/app/dipo/service/DipoService; differs");
                    }
                    if (!new HashSet<>(differing).equals(expected))
                        throw new IllegalStateException(differing.toString());
                    checkRoundTrip(targetOriginal, result, names);
                    plannedFiles = new LinkedHashMap<>(result.files);
                    if ("HKMC_DiPO".equals(app)) {
                        writeTreeParallel(new File(work, "planned"),
                                filterPaths(plannedFiles, Collections.emptySet(), "kr/danpung/", "com/ev6/cpwl/"));
                    } else if ("Bluetooth".equals(app)) {
                        writeTreeParallel(new File(work, "planned"),
                                filterPaths(plannedFiles, Collections.singleton("com/mnsoft/navi/b.smali")));
                    }
                }
            } else if ("build".equals(cmd)) {
                if (targetDeo == null) {
                    targetDeo = deodex(system, app);
                }
                if (targetText == null) {
                    targetText = readTreeParallel(new File(work, "target"));
                }
                Map<String, String> planned = plannedFiles != null
                        ? new LinkedHashMap<>(plannedFiles)
                        : new LinkedHashMap<>();
                File plannedDir = new File(work, "planned");
                if (plannedDir.isDirectory()) {
                    planned.putAll(readTreeParallel(plannedDir));
                }
                byte[] out = Dex.assembleOver(targetDeo, targetText, planned, 18);
                Py.writeBytes(new File(work, app + ".dex"), out);
                Map<String, String> finalText = Dex.disassemble(out, 18);
                writeSessionAudit(new File(work, "session-audit.json"), targetText, finalText);
            } else {
                throw new IllegalArgumentException("unknown session command: " + cmd);
            }
            proto.print("OK\n");
            proto.flush();
        }
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        if ("diff-methods".equals(mode)) {
            runDiffMethods(args);
            return;
        }
        if ("diff-trees".equals(mode)) {
            runDiffTrees(args);
            return;
        }
        if ("pack-fp".equals(mode)) {
            runPackFp(args);
            return;
        }
        String app = args[1];
        File old = new File(args[2]), system = new File(args[3]);
        File pack = new File(args[4]), work = new File(args[5], app);
        if ("session".equals(mode)) {
            runSession(app, old, system, pack, work);
            return;
        }
        work.mkdirs();

        if (mode.equals("build")) {
            Map<String, String> target = readTreeParallel(new File(work, "target"));
            Map<String, String> planned = readTreeParallel(new File(work, "planned"));
            byte[] out = Dex.assembleOver(deodex(system, app), target, planned, 18);
            Py.writeBytes(new File(work, app + ".dex"), out);
            writeTreeParallel(new File(work, "final"), Dex.disassemble(out, 18));
            return;
        }

        Map<String, Smali.Cls> fp = Smali.fromTexts(Main.unzipTree(new File(pack, "fp/" + app + ".zip")));
        Fp.Delta delta = Fp.read(new File(pack, "delta/" + app + ".delta"));
        if (mode.equals("prepare")) {
            Map<String, String> stock = Dex.text(deodex(old, app));
            Port.Result ref = Fp.port(fp, delta, Smali.fromTexts(stock),
                    Collections.emptyMap(), new Names(null, null, null));
            if (!ref.conflicts.isEmpty()) throw new IllegalStateException(ref.conflicts.toString());
            writeTreeParallel(new File(work, "stock"), stock);
            writeTreeParallel(new File(work, "patch"), ref.files);
            Map<String, String> target = Dex.text(deodex(system, app));
            writeTreeParallel(new File(work, "target"), target);
            Learn learn = new Learn(fp, Fp.learnTree(target));
            learn.run();
            Main.saveNames(new File(work, "auto.names"), learn.clsMap(), learn.memMap());
            return;
        }

        Map<String, String> cls = new LinkedHashMap<>(), mem = new LinkedHashMap<>();
        if (!Main.loadNames(new File(work, "map.names"), cls, mem))
            throw new IllegalStateException("이름 대응표 누락");
        Map<String, String> text = readTreeParallel(new File(work, "target"));
        Map<String, Smali.Cls> original = Smali.fromTexts(text);
        Map<String, String> res = Main.refRes(pack, app, new File(system, "app/" + app + ".apk"));
        Names names = new Names(cls, mem, res);
        Port.Result result = Fp.port(fp, delta, Smali.fromTexts(text),
                Port.loadOverrides(new File(work, "overrides")), names);
        if (mode.equals("probe")) {
            for (String[] issue : result.issues) {
                if (!issue[0].equals("body")) throw new IllegalStateException(result.conflicts.toString());
                String id = issue[3], key = Smali.msig(issue[4]);
                List<String> body = names.segTo(id, original.get(id).methods().get(key), true);
                Py.writeText(new File(work, Port.bodyHash(body) + ".body"), String.join("\n", body) + "\n");
            }
            return;
        }
        if (!mode.equals("patch") || !result.conflicts.isEmpty())
            throw new IllegalStateException(result.conflicts.toString());
        List<String> differing = Fp.refCheck(fp, delta, Fp.checkTree(fp, delta, original, cls),
                new Names(cls, mem, res));
        Set<String> expected = new HashSet<>();
        // 아래 두 멤버의 순정 본문·속성은 Python에서 검사하고 그대로 남긴다.
        if (app.equals("HKMC_DiPO")) {
            expected.add("Lcom/daudio/app/dipo/service/DipoService;->A(Z)V differs");
            expected.add("Lcom/daudio/app/dipo/service/w;->R:Lcom/daudio/app/dipo/service/DipoService; differs");
        }
        if (!new HashSet<>(differing).equals(expected)) throw new IllegalStateException(differing.toString());
        checkRoundTrip(original, result, names);
        writeTreeParallel(new File(work, "planned"), result.files);
    }
}
