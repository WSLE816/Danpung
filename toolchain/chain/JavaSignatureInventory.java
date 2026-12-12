import java.nio.file.*;
import java.util.*;
import org.jf.dexlib2.*;
import org.jf.dexlib2.iface.*;
import org.jf.dexlib2.iface.value.*;

public final class JavaSignatureInventory {
    static final Set<String> wanted = new HashSet<>(Arrays.asList(
        "Landroid/phoneprojection/IPPManager;", "Landroid/phoneprojection/IPPManager$Stub;",
        "Landroid/phoneprojection/IPPActionListener;", "Landroid/phoneprojection/IPPActionListener$Stub;",
        "Landroid/phoneprojection/IWLDeviceListener;", "Landroid/phoneprojection/IWLDeviceListener$Stub;",
        "Landroid/phoneprojection/WLDeviceInfo;", "Landroid/dipo/DiPOManager;", "Landroid/os/ServiceManager;",
        "Lcom/hkmc/Feature;", "Lcom/hkmc/userprofile/UserProfileManager;",
        "Lcom/daudio/app/dipo/telechips/CarPlayService;", "Lcom/daudio/app/dipo/telechips/CarPlayReturn;",
        "Lcom/ev6/cpwl/Bridge;", "Lcom/broadcom/bt/hfdevice/hfbtcm/HfDeviceBTCMManager;"));

    static String constant(EncodedValue v) {
        if (v == null) return "";
        if (v instanceof IntEncodedValue) return "I:" + ((IntEncodedValue) v).getValue();
        if (v instanceof BooleanEncodedValue) return "Z:" + ((BooleanEncodedValue) v).getValue();
        if (v instanceof StringEncodedValue) {
            return "S:" + Base64.getEncoder().encodeToString(
                ((StringEncodedValue) v).getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return "TYPE:" + v.getValueType();
    }

    public static void main(String[] args) throws Exception {
        List<Path> paths = new ArrayList<>();
        try (java.util.stream.Stream<Path> stream = Files.list(Path.of(args[0]))) {
            stream.filter(p -> p.toString().endsWith(".odex") || p.toString().endsWith(".jar"))
                  .sorted()
                  .forEach(paths::add);
        }
        for (int index = 1; index < args.length - 1; index++) {
            paths.add(Path.of(args[index]));
        }
        List<String> out = new ArrayList<>();
        Set<String> found = new HashSet<>();
        for (Path p : paths) {
            if (p.toString().endsWith(".jar")) {
                try (java.util.zip.ZipFile archive = new java.util.zip.ZipFile(p.toFile())) {
                    if (archive.getEntry("classes.dex") == null) continue;
                }
            }
            DexFile dex = DexFileFactory.loadDexFile(p.toFile(), Opcodes.forApi(18));
            for (ClassDef c : dex.getClasses()) {
                if (wanted.contains(c.getType()) || c.getType().endsWith("/aW;")) {
                    if (c.getType().endsWith("/aW;")) wanted.add(c.getType());
                    if (!found.add(c.getType())) {
                        throw new IllegalStateException("Duplicate requested type " + c.getType());
                    }
                    out.add(String.join("\t", "CLASS", p.toString(), c.getType(),
                        "" + c.getAccessFlags(), "" + c.getSuperclass(), String.join(",", c.getInterfaces())));
                    for (Field f : c.getFields()) {
                        out.add(String.join("\t", "FIELD", c.getType(), f.getName(), f.getType(),
                            "" + f.getAccessFlags(), constant(f.getInitialValue())));
                    }
                    for (Method m : c.getMethods()) {
                        List<String> thrown = new ArrayList<>();
                        for (Annotation a : m.getAnnotations()) {
                            if (a.getType().equals("Ldalvik/annotation/Throws;")) {
                                for (AnnotationElement e : a.getElements()) {
                                    if (e.getValue() instanceof ArrayEncodedValue) {
                                        for (EncodedValue v : ((ArrayEncodedValue) e.getValue()).getValue()) {
                                            thrown.add(((TypeEncodedValue) v).getValue());
                                        }
                                    }
                                }
                            }
                        }
                        StringBuilder signature = new StringBuilder("(");
                        for (CharSequence parameter : m.getParameterTypes()) signature.append(parameter);
                        signature.append(")").append(m.getReturnType());
                        out.add(String.join("\t", "METHOD", c.getType(), m.getName(), signature.toString(),
                            "" + m.getAccessFlags(), String.join(",", thrown)));
                    }
                }
            }
        }
        if (!found.equals(wanted)) {
            Set<String> missing = new HashSet<>(wanted);
            missing.removeAll(found);
            throw new IllegalStateException("Missing " + missing);
        }
        Collections.sort(out);
        Files.write(Path.of(args[args.length - 1]), out);
        System.out.println("Signature-only classes=" + found.size() + " records=" + out.size());
    }
}
