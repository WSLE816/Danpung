package kr.danpung.usbexisting;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public final class IapNativeHealthTest {
    private static File record(File dir, String key) {
        return new File(dir, "danpung-iap-native." + key);
    }

    private static void expect(File dir, String key, String value) throws Exception {
        File file = record(dir, key);
        if (value == null) {
            if (file.exists()) throw new AssertionError(key + " still exists");
        } else {
            String actual = new String(Files.readAllBytes(file.toPath()), StandardCharsets.US_ASCII);
            if (!value.equals(actual)) throw new AssertionError(key + ": " + actual);
        }
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createDirectory(new File("iap-native-test").toPath()).toFile().getCanonicalFile();
        String gen="aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
        String marker="v2 "+gen+" 1\n";
        IapNativeHealth.begin(dir, gen);
        expect(dir, "pending", marker);
        IapNativeHealth.end(dir, IapNativeHealth.REJECTED, gen);
        expect(dir, "fault", marker);
        expect(dir, "pending", null);

        IapNativeHealth.begin(dir, gen);
        IapNativeHealth.begin(dir, gen);
        IapNativeHealth.end(dir, 0, gen);
        expect(dir, "pending", marker);
        expect(dir, "interrupted", null);
        // A new request encounters a prior request that never reached end().
        IapNativeHealth.abandon();
        IapNativeHealth.begin(dir, gen);
        expect(dir, "interrupted", marker);
        IapNativeHealth.end(dir, 0, gen);
        expect(dir, "pending", null);
        Files.write(record(dir,"pending").toPath(),marker.getBytes(StandardCharsets.US_ASCII));
        IapNativeHealth.end(dir,0,gen);
        expect(dir,"pending",marker);
        IapNativeHealth.begin(dir,gen);
        IapNativeHealth.begin(dir,gen);
        IapNativeHealth.abandon();
        IapNativeHealth.end(dir,0,gen);
        expect(dir,"pending",marker);
        IapNativeHealth.begin(dir,gen);
        IapNativeHealth.end(dir,0,gen);
        expect(dir,"pending",null);
        IapNativeHealth.begin(dir,"short");
        expect(dir,"pending","v2 unknown 1\n");
        IapNativeHealth.end(dir,0,"short");
        expect(dir,"pending",null);
        expect(dir, "fault", marker);
        expect(dir, "tmp", null);
        if (IapNativeHealth.classify(new InvocationTargetException(new UnsatisfiedLinkError())) != 2 ||
                IapNativeHealth.classify(new IllegalArgumentException()) != 3)
            throw new AssertionError("unexpected reason code");
        System.out.println("iAP2 JNI failure and interrupted handoff records passed");
    }
}
