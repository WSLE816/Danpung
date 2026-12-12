import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import org.antlr.runtime.CommonTokenStream;
import org.antlr.runtime.tree.CommonTree;
import org.antlr.runtime.tree.CommonTreeNodeStream;
import org.jf.baksmali.Baksmali;
import org.jf.baksmali.BaksmaliOptions;
import org.jf.dexlib2.DexFileFactory;
import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.VersionMap;
import org.jf.dexlib2.analysis.ClassPath;
import org.jf.dexlib2.analysis.ClassPathResolver;
import org.jf.dexlib2.analysis.InlineMethodResolver;
import org.jf.dexlib2.dexbacked.DexBackedDexFile;
import org.jf.dexlib2.dexbacked.DexBackedOdexFile;
import org.jf.dexlib2.iface.MultiDexContainer;
import org.jf.dexlib2.util.SyntheticAccessorResolver;
import org.jf.dexlib2.writer.builder.DexBuilder;
import org.jf.dexlib2.writer.io.MemoryDataStore;
import org.jf.smali.smaliFlexLexer;
import org.jf.smali.smaliParser;
import org.jf.smali.smaliTreeWalker;

/**
 * Deterministic POSIX-sorted smali assembler and persistent warm JVM worker for Windows builds.
 *
 * org.jf.smali.Smali collects input files in a TreeSet<File>, whose File.compareTo on Windows
 * uses WinNTFileSystem.compareToIgnoreCase() — dropping case-colliding classes (A.smali/a.smali)
 * and diverging from Linux UnixFileSystem.compare() ordering. Sorting relative POSIX paths with
 * String::compareTo, lexing/parsing files in parallel chunks, and walking/interning ASTs strictly
 * sequentially in POSIX order reproduces Linux smali -j 1 DEX bytes bit-for-bit at high speed.
 *
 * The `daemon` mode keeps the JIT, dexlib2/baksmali/smali, javac and D8 warm in-process across
 * repeated build invocations, communicating over a line-oriented tab/base64 protocol on stdin/stdout.
 */
public final class SmaliTool {
    private static final int CHUNK_SIZE = 256;

    private SmaliTool() {}

    private static final class ParsedFile {
        final String rel;
        final CommonTokenStream tokens;
        final CommonTree tree;

        ParsedFile(String rel, CommonTokenStream tokens, CommonTree tree) {
            this.rel = rel;
            this.tokens = tokens;
            this.tree = tree;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "daemon".equals(args[0])) {
            runDaemon();
            return;
        }
        if (args.length != 4 || !"assemble".equals(args[0])) {
            System.err.println("usage: SmaliTool assemble <api> <out.dex> <smali_dir> | daemon");
            System.exit(2);
        }
        int api = Integer.parseInt(args[1]);
        Path outDex = Paths.get(args[2]);
        Path root = Paths.get(args[3]);
        int threads = Math.max(1, Math.min(16, Runtime.getRuntime().availableProcessors()));
        ExecutorService pool = threads > 1 ? Executors.newFixedThreadPool(threads) : null;
        try {
            assemble(api, outDex, root, pool);
        } finally {
            if (pool != null) {
                pool.shutdownNow();
            }
        }
    }

    private static ParsedFile parseOne(Path root, String rel, int api) throws Exception {
        File file = root.resolve(rel).toFile();
        try (InputStreamReader reader = new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)) {
            smaliFlexLexer lexer = new smaliFlexLexer(reader, api);
            lexer.setSourceFile(file);
            CommonTokenStream tokens = new CommonTokenStream(lexer);
            smaliParser parser = new smaliParser(tokens);
            parser.setVerboseErrors(false);
            parser.setAllowOdex(false);
            parser.setApiLevel(api);
            smaliParser.smali_file_return result = parser.smali_file();
            if (parser.getNumberOfSyntaxErrors() > 0 || lexer.getNumberOfSyntaxErrors() > 0) {
                throw new IOException(rel + ": smali syntax error");
            }
            return new ParsedFile(rel, tokens, (CommonTree) result.getTree());
        }
    }

    private static void assemble(int api, Path outDex, Path root, ExecutorService pool) throws Exception {
        List<String> relPaths = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            walk.filter(Files::isRegularFile).forEach(p -> {
                String rel = root.relativize(p).toString().replace('\\', '/');
                if (rel.endsWith(".smali")) {
                    relPaths.add(rel);
                }
            });
        }
        Collections.sort(relPaths);

        DexBuilder builder = new DexBuilder(Opcodes.forApi(api));
        for (int start = 0; start < relPaths.size(); start += CHUNK_SIZE) {
            int end = Math.min(start + CHUNK_SIZE, relPaths.size());
            List<ParsedFile> parsed = new ArrayList<>(end - start);
            if (pool != null && end - start > 1) {
                List<Callable<ParsedFile>> tasks = new ArrayList<>(end - start);
                for (int i = start; i < end; i++) {
                    final String rel = relPaths.get(i);
                    tasks.add(() -> parseOne(root, rel, api));
                }
                try {
                    for (Future<ParsedFile> f : pool.invokeAll(tasks)) {
                        parsed.add(f.get());
                    }
                } catch (ExecutionException ex) {
                    Throwable cause = ex.getCause();
                    if (cause instanceof Exception) {
                        throw (Exception) cause;
                    }
                    throw new IOException(cause);
                }
            } else {
                for (int i = start; i < end; i++) {
                    parsed.add(parseOne(root, relPaths.get(i), api));
                }
            }
            for (ParsedFile pf : parsed) {
                CommonTreeNodeStream treeStream = new CommonTreeNodeStream(pf.tree);
                treeStream.setTokenStream(pf.tokens);
                smaliTreeWalker walker = new smaliTreeWalker(treeStream);
                walker.setApiLevel(api);
                walker.setVerboseErrors(false);
                walker.setDexBuilder(builder);
                walker.smali_file();
                if (walker.getNumberOfSyntaxErrors() > 0) {
                    throw new IOException(pf.rel + ": smali tree error");
                }
            }
        }

        Path parent = outDex.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        MemoryDataStore store = new MemoryDataStore();
        builder.writeTo(store);
        Files.write(outDex, store.getData());
    }

    private static void baksmaliD(int api, int jobs, Path outDir, Path dexPath) throws Exception {
        Files.createDirectories(outDir);
        DexBackedDexFile dexFile = DexFileFactory.loadDexFile(dexPath.toFile(), Opcodes.forApi(api));
        BaksmaliOptions options = new BaksmaliOptions();
        options.syntheticAccessorResolver = new SyntheticAccessorResolver(dexFile.getOpcodes(), dexFile.getClasses());
        if (!Baksmali.disassembleDexFile(dexFile, outDir.toFile(), jobs, options)) {
            throw new IOException("baksmali d failed: " + dexPath);
        }
    }

    private static List<String> splitNonEmpty(String raw, String sep) {
        if (raw == null || raw.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>();
        int start = 0;
        while (start <= raw.length()) {
            int idx = raw.indexOf(sep, start);
            String part = idx < 0 ? raw.substring(start) : raw.substring(start, idx);
            if (!part.isEmpty()) {
                out.add(part);
            }
            if (idx < 0) {
                break;
            }
            start = idx + sep.length();
        }
        return out;
    }

    private static void baksmaliX(
            int api,
            int jobs,
            Path outDir,
            Path odexPath,
            List<String> searchDirs,
            List<String> bootEntries,
            List<String> extraEntries
    ) throws Exception {
        Files.createDirectories(outDir);
        Opcodes opcodes = Opcodes.forApi(api);
        MultiDexContainer<? extends DexBackedDexFile> container =
                DexFileFactory.loadDexContainer(odexPath.toFile(), opcodes);
        List<String> entryNames = container.getDexEntryNames();
        if (entryNames.size() != 1) {
            throw new IOException(odexPath + ": expected 1 dex entry, got " + entryNames.size());
        }
        MultiDexContainer.DexEntry<? extends DexBackedDexFile> entry = container.getEntry(entryNames.get(0));
        DexBackedDexFile dexFile = entry.getDexFile();
        ClassPathResolver resolver = new ClassPathResolver(searchDirs, bootEntries, extraEntries, entry);
        BaksmaliOptions options = new BaksmaliOptions();
        options.deodex = true;
        options.classPath = new ClassPath(resolver.getResolvedClassProviders(), false, VersionMap.mapApiToArtVersion(api));
        if (dexFile instanceof DexBackedOdexFile) {
            options.inlineResolver = InlineMethodResolver.createInlineMethodResolver(
                    ((DexBackedOdexFile) dexFile).getOdexVersion());
        }
        options.syntheticAccessorResolver = new SyntheticAccessorResolver(dexFile.getOpcodes(), dexFile.getClasses());
        if (!Baksmali.disassembleDexFile(dexFile, outDir.toFile(), jobs, options)) {
            throw new IOException("baksmali x failed: " + odexPath);
        }
    }

    private static void runJavac(String[] args, PrintStream capture) throws Exception {
        PrintWriter pw = new PrintWriter(capture, true);
        try {
            Class<?> javacCls = Class.forName("com.sun.tools.javac.Main");
            Method compile = javacCls.getMethod("compile", String[].class, PrintWriter.class);
            int rc = ((Integer) compile.invoke(null, args, pw)).intValue();
            pw.flush();
            if (rc != 0) {
                throw new IOException("javac exited with rc=" + rc);
            }
        } catch (InvocationTargetException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw new IOException(cause);
        }
    }

    private static void runD8(String[] args, ExecutorService pool) throws Exception {
        try {
            Class<?> originCls = Class.forName("com.android.tools.r8.origin.Origin");
            Object unknownOrigin = originCls.getMethod("unknown").invoke(null);
            Class<?> d8CmdCls = Class.forName("com.android.tools.r8.D8Command");
            Method parse = d8CmdCls.getMethod("parse", String[].class, originCls);
            Object builder = parse.invoke(null, args, unknownOrigin);
            Object cmd = builder.getClass().getMethod("build").invoke(builder);
            Class<?> d8Cls = Class.forName("com.android.tools.r8.D8");
            if (pool != null) {
                d8Cls.getMethod("run", d8CmdCls, ExecutorService.class).invoke(null, cmd, pool);
            } else {
                d8Cls.getMethod("run", d8CmdCls).invoke(null, cmd);
            }
        } catch (InvocationTargetException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw new IOException(cause);
        }
    }

    private static void runDaemon() throws Exception {
        PrintStream proto = new PrintStream(new FileOutputStream(FileDescriptor.out), false, "UTF-8");
        int threads = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors()));
        ExecutorService pool = threads > 1 ? Executors.newFixedThreadPool(threads) : null;
        Base64.Encoder b64 = Base64.getEncoder();
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        try {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isEmpty()) {
                    continue;
                }
                String[] parts = line.split("\t", -1);
                String op = parts[0];
                if ("quit".equals(op)) {
                    proto.print("OK \n");
                    proto.flush();
                    return;
                }
                ByteArrayOutputStream cap = new ByteArrayOutputStream();
                PrintStream capPs = new PrintStream(cap, true, "UTF-8");
                System.setOut(capPs);
                System.setErr(capPs);
                boolean ok = true;
                try {
                    if ("assemble".equals(op)) {
                        if (parts.length != 4) {
                            throw new IllegalArgumentException("assemble expects 3 args");
                        }
                        assemble(Integer.parseInt(parts[1]), Paths.get(parts[2]), Paths.get(parts[3]), pool);
                    } else if ("baksmali-d".equals(op)) {
                        if (parts.length != 5) {
                            throw new IllegalArgumentException("baksmali-d expects 4 args");
                        }
                        baksmaliD(Integer.parseInt(parts[1]), Integer.parseInt(parts[2]),
                                Paths.get(parts[3]), Paths.get(parts[4]));
                    } else if ("baksmali-x".equals(op)) {
                        if (parts.length != 8) {
                            throw new IllegalArgumentException("baksmali-x expects 7 args");
                        }
                        baksmaliX(
                                Integer.parseInt(parts[1]),
                                Integer.parseInt(parts[2]),
                                Paths.get(parts[3]),
                                Paths.get(parts[4]),
                                splitNonEmpty(parts[5], "\u001f"),
                                splitNonEmpty(parts[6], ":"),
                                splitNonEmpty(parts[7], ":")
                        );
                    } else if ("javac".equals(op)) {
                        runJavac(Arrays.copyOfRange(parts, 1, parts.length), capPs);
                    } else if ("d8".equals(op)) {
                        runD8(Arrays.copyOfRange(parts, 1, parts.length), pool);
                    } else {
                        throw new IllegalArgumentException("unknown op: " + op);
                    }
                } catch (Throwable t) {
                    ok = false;
                    t.printStackTrace(capPs);
                } finally {
                    capPs.flush();
                }
                String diag = b64.encodeToString(cap.toByteArray());
                proto.print((ok ? "OK " : "ERR ") + diag + "\n");
                proto.flush();
            }
        } finally {
            if (pool != null) {
                pool.shutdownNow();
            }
        }
    }
}
