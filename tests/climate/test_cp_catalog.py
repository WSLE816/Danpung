import hashlib
from pathlib import Path
import plistlib
import subprocess
import sys
import tempfile
import unittest

from tests.core.carplay_host_fixture import compile_host
from tools.build import compile_java, host_library, jdk


ROOT=Path(__file__).resolve().parents[2]
JAVA="""package kr.danpung.cpc;
import java.util.*;
public class CatalogDump {
 public static void main(String[] args){
  System.load(args[2]);
  Map<?,?> initial=(Map<?,?>)OpackCodec.decode(VsData.values());
  byte[] data=CpClimateCatalog.filter(0,null,Integer.parseInt(args[0]),Integer.parseInt(args[1]),
    new HashSet<Long>(),new HashMap<Long,Object>(),new HashSet<Long>(),new HashSet<Long>(),new HashMap<Long,String>());
  for(Object a:(List<?>)OpackCodec.decode(data)){
   Map<?,?> ac=(Map<?,?>)a;
   for(Object s:(List<?>)ac.get("services")){
    Map<?,?> sv=(Map<?,?>)s;
    for(Object c:(List<?>)sv.get("characteristics")){
     Map<?,?> ch=(Map<?,?>)c;
     Object max=ch.get("maximumValue");
     String key=((Number)ch.get("type")).intValue()==0x36000065 ? (String)ch.get("initialValue") : "-";
     if(((Number)ac.get("iid")).intValue()==512 && !"-".equals(key) && !key.equals(initial.get(ch.get("iid"))))
       throw new AssertionError("OPACK initial vehicleLayoutKey mismatch at "+ch.get("iid"));
     System.out.println(ac.get("iid")+" "+sv.get("iid")+" "+ch.get("iid")+" "+
       (max instanceof Number ? ((Number)max).longValue() : -1)+" "+ch.get("format")+" "+key);
    }
   }
  }
 }
}"""

class CarPlayCatalogTest(unittest.TestCase):
    def test_embedded_edit_budget_covers_every_mask(self):
        # Every array list consumes at most its length byte and all reference
        # bytes. Include writes to both shared temperature values for each
        # zone even when the two updates happen to target the same bytes.
        rust = ROOT / "src/d-native/crates/d-danpung-cp/src/catalog.rs"
        self.assertIn("const EDIT_LIMIT: usize = 192;", rust.read_text(encoding="utf8"))
        for path in ("kr-cpclimate/data/vspi.bplist", "kr-cptheme/data/vspi-theme.bplist",
                     "d-native/crates/d-danpung-cp/src/vspi-demo.bplist"):
            doc = plistlib.loads((ROOT / "src" / path).read_bytes())
            bound = 0
            for plugin in doc["pluginConfigs"]:
                bound += 1 + 2 * len(plugin["accessories"])
                for accessory in plugin["accessories"]:
                    if accessory["iid"] not in (512, 1024):
                        continue
                    bound += 8 + 1 + 2 * len(accessory["services"])
                    for svc in accessory["services"]:
                        iid = svc["iid"]
                        if iid in (518, 532):
                            bound += 16  # doubles
                        if iid in (513, 1025, 1029, 570, 1033, 1037, 1041, 1045):
                            bound += 1 + 2 * len(svc["characteristics"])
                            if iid != 513:
                                bound += 2 * sum(c["iid"] == iid + 1 for c in svc["characteristics"])
            self.assertLessEqual(bound, 192, path)

    def test_compact_payloads_restore_the_original_bytes(self):
        # These are the original OPACK payloads sent to the phone, independent
        # of the serializer and the representation used in Danpung's ODEX.
        expected = [
            (25682, "0ad87aad9507dc5fd45f479687334a9a1cbf1d7a12674dcb1067e035a56759cc"),
            (869, "7ed4eaf0a2aa75843abc899a7059f30232be556651ce582baf8688feae197a50"),
        ]
        expected += [
            (4450, "ee680bc8235fbb1cad78dfec3a58ef11703cf2cd36badfabfe097b1ad27d6860"),
            (8680, "b1c602e3e05adf79033ec2564200e5feeac79911273e99415cc41571bf28b094"),
            (184, "506a990dea2e3f5cbd0a134adce19de45684f24526f43b8265b6f5f68590525b"),
            (388, "1ec0da6cd729f3ef80b51d1b229d8b9a39b953b09ba29a69f15e726fb2df3889"),
        ]
        # Raw phone bytes from the previous JVM assembler for all styles,
        # standard and demo, including multibyte replacement names.
        expected += [
            (25682, "be144da0cf698548ffbe839e0809dc91875c781fbe886f4584664ca8773f44ec"),
            (25886, "6f53888543ba875eab7b9b33f4ed82fe9f4430c5cecb95e450ade6a13d12a8bf"),
            (25913, "3c26817a90393866a83c25cf363332cecc2aa7ebd701092d3d507a2495797bad"),
            (184, "506a990dea2e3f5cbd0a134adce19de45684f24526f43b8265b6f5f68590525b"),
            (388, "1ec0da6cd729f3ef80b51d1b229d8b9a39b953b09ba29a69f15e726fb2df3889"),
            (400, "b3d4b37a07b72f6f1143802e83a08cd2a65fe8df29ecdd556cfa066d50a6065f"),
            (26009, "ebc4044446d5ff6d0fdbbd0db43ba600e116cb72a664bbb89f2ee151cf4e6ead"),
            (31289, "8e165524eba13dcaa214d87edbcbdeca89d6c42e5f7fceb2b10c51553082c7ac"),
        ]
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            test = work / "ReadCatalog.java"
            test.write_text("""package kr.danpung.cpc;
import java.io.FileOutputStream;
public class ReadCatalog {
    public static void main(String[] args) throws Exception {
        System.load(args[0]);
        for (int i = 0; i < 6; ++i) {
            byte[] sample = VsData.catalog(i);
            sample[0] = 0;
            FileOutputStream output = new FileOutputStream(args[i+1]);
            try { output.write(VsData.catalog(i)); }
            finally { output.close(); }
            int n = sample.length;
            for (int wrong : new int[]{1,n-1,n+1}) {
                byte[] target = new byte[wrong];
                int rc = kr.danpung.dnative.DCarPlayBridge.vehicleFrame(4,target,0,wrong,new int[0],i);
                if (rc >= 0 || !java.util.Arrays.equals(target,new byte[wrong]))
                    throw new AssertionError("accepted wrong size");
            }
        }
        for (int id : new int[]{-1, 6, Integer.MAX_VALUE}) {
            try { VsData.catalog(id); throw new AssertionError("accepted invalid catalog"); }
            catch (IllegalArgumentException expected) { }
        }
        int[] modes={0,1,1,4,5,5,1,3};
        String[] labels={"","","Model-국내","","","abc🧊","M123456789012345678901234567890123456789가",""};
        for(int caseId=0;caseId<modes.length;caseId++) {
            int mode=modes[caseId];
            byte[] tag=labels[caseId].getBytes("UTF-8");
            byte[] buf=java.util.Arrays.copyOf(tag,(mode>=4?1024:mode==3?36864:27648)+6*tag.length);
            int[] io=new int[80];
            io[0]=0x3fffff; io[1]=127; io[2]=mode;
            int n=kr.danpung.dnative.DCarPlayBridge.vehicleFrame(12,buf,0,buf.length,io,tag.length);
            if(n<=0 || io[0]<2 || n+io[0]>buf.length || io[1]<2 || io[1]>io.length
                    || (mode>=4 && io[1]!=2) || (buf[n]&255)!=239 || buf[n+io[0]-1]!=3)
                throw new AssertionError("missing or overlapping local metadata");
            try (FileOutputStream dest=new FileOutputStream(args[7+caseId])) {
                dest.write(buf,0,n);
            }
        }
        for(int code=0;code<6;code++) {
            int[] io=new int[code==0?79:80];io[0]=0x3fffff;io[1]=127;
            io[2]=code==1 ? 2 : code==2 ? 3 : code==3 ? 5 : 0;
            byte[] buf=new byte[code==4 ? 12000 : 36864];
            if (code==3)buf[0]=(byte)255;
            byte[] old=buf.clone();
            int[] prior=io.clone();
            long size=code==2||code==3?1:code==5?1025:0;
            if(kr.danpung.dnative.DCarPlayBridge.vehicleFrame(12,buf,0,buf.length,io,size)>=0
                    || !java.util.Arrays.equals(old,buf) || !java.util.Arrays.equals(prior,io))
                throw new AssertionError("invalid composition modified output "+code);
        }
    }
}""", encoding="utf-8")
            # Malformed, short and trailing compressed data are exercised on
            # the native decoder directly. JNI accepts only built-in tables.
            out = [work / name for name in ("config", "values", "index", "demo", "style", "style-dbx")]
            out.extend(work / f"compiled-{n}" for n in range(8))
            base = ROOT/"src/kr-cpclimate/java/kr/danpung"
            compile_java([ROOT/"src/kr-lanes/NativeFiles.java", base/"dnative/DCarPlayBridge.java",
                          base/"cpc/VsData.java", test], work/"classes")
            subprocess.run([jdk("java"), "-Xcheck:jni", "-cp", work/"classes", "kr.danpung.cpc.ReadCatalog",
                            host_library("d-carplay","DCarPlay"), *out], check=True)
            self.assertEqual([(p.stat().st_size, hashlib.sha256(p.read_bytes()).hexdigest()) for p in out], expected)

    def test_generated_catalog_is_current(self):
        subprocess.run([sys.executable,"-B",str(ROOT/"toolchain/native-features/cp_catalog.py")],check=True)

    def test_shared_front_auto_and_air_direction_keep_all_climate_controls(self):
        for path in ("src/kr-cpclimate/data/vspi.bplist", "src/kr-cptheme/data/vspi-theme.bplist"):
            with self.subTest(path=path):
                items = plistlib.loads((ROOT / path).read_bytes())["pluginConfigs"][0]["accessories"]
                services = [s for a in items if a["iid"] in (512, 1024) for s in a["services"]]
                positions = {s["iid"]: (c["iid"], c["initialValue"]) for s in services
                             for c in s["characteristics"] if c["type"] == 0x36000065}
                self.assertEqual({k: positions[k] for k in (529, 548, 558)}, {
                    529: (569, "seat_front"), 548: (552, "seat_front"), 558: (562, "seat_front")})
                for side, sids in (("left", (518, 523, 537, 563, 1025, 1041)), ("right", (532, 566, 1029, 1045))):
                    for sid in sids:
                        self.assertEqual(positions[sid][1], "seat_front_" + side)
                self.assertNotIn(570, positions)
                self.assertEqual(positions[544], (547, "windshield_rear"))
                writable = sorted(c["iid"] for s in services for c in s["characteristics"] if c["writable"])
                self.assertEqual(writable, [
                    515, 516, 517, 519, 520, 524, 525, 526, 528, 530, 533, 534, 538, 541, 545,
                    549, 550, 559, 560, 564, 567, 571, 1026, 1027, 1030, 1031, 1034, 1035, 1038, 1039, 1042, 1046])

    def test_ultra_preserves_all_accessories_and_r1_theme_characteristics(self):
        standard_path = ROOT / "src/kr-cpclimate/data/vspi.bplist"
        ultra_path = ROOT / "src/kr-cptheme/data/vspi-theme.bplist"
        r1_path = ROOT / "toolchain/native-recipes/carplay-core/r1/vspi-theme.bplist"
        standard_data = standard_path.read_bytes()
        ultra_data = ultra_path.read_bytes()
        standard = plistlib.loads(standard_data)
        ultra = plistlib.loads(ultra_data)
        r1 = plistlib.loads(r1_path.read_bytes())

        for doc in (standard, ultra):
            self.assertEqual(doc["pluginMapping"], {"Danpung": 0})
            self.assertEqual(doc["pluginConfigs"][0]["name"], "Danpung")

        standard_items = standard["pluginConfigs"][0]["accessories"]
        ultra_items = ultra["pluginConfigs"][0]["accessories"]
        expected_ids = [256, 1280, 512, 1024, 768, 1536, 1792, 2048, 2304, 5888, 4352, 3584]
        ids = [a["iid"] for a in standard_items]
        self.assertEqual(ids, expected_ids)
        self.assertEqual(len(set(ids)), 12)
        self.assertEqual([a["iid"] for a in ultra_items], expected_ids)

        by_iid = {a["iid"]: a for a in standard_items}

        def char_initials(accessory):
            return {c["iid"]: c["initialValue"] for s in accessory["services"]
                    for c in s["characteristics"] if "initialValue" in c}

        c1280 = char_initials(by_iid[1280])
        self.assertEqual(c1280[1282], "DanpungVersion")
        self.assertEqual(c1280[1284], "0.9.7-r4")
        self.assertEqual(c1280[1290], "DanpungBuild")
        self.assertEqual(c1280[1292], "0.9.7-r4 (Gen5W)")
        self.assertEqual(c1280[1300], "단풍 (Danpung)")

        c2304 = char_initials(by_iid[2304])
        self.assertEqual(c2304[2308], "시스템")
        self.assertEqual(c2304[2319], "미디어")

        c4352 = char_initials(by_iid[4352])
        self.assertEqual(c4352[4354], "")

        c5888 = char_initials(by_iid[5888])
        self.assertEqual(c5888, {5890: 151, 5891: 162, 5892: 671, 5893: 1082, 5895: "ko"})

        self.assertEqual(by_iid[512]["version"], "1.00512")
        self.assertEqual(by_iid[1024]["version"], "1.01024")
        self.assertEqual(len(by_iid[512]["version"].encode("ascii")), 7)
        self.assertEqual(len(by_iid[1024]["version"].encode("ascii")), 7)
        for blob in (standard_data, ultra_data):
            self.assertEqual(blob.count(b"\x571.00512"), 1)
            self.assertEqual(blob.count(b"\x571.01024"), 1)

        forbidden = ("LIVI", "LiviVersion", "0.1.0", "LiviVersionBuildDate", "Musik", "DAB", "DAB+")

        def collect_strings(node):
            if isinstance(node, str):
                yield node
            elif isinstance(node, list):
                for item in node:
                    yield from collect_strings(item)
            elif isinstance(node, dict):
                for k, v in node.items():
                    yield from collect_strings(k)
                    yield from collect_strings(v)

        for label, doc in (("standard", standard), ("ultra", ultra)):
            for text in collect_strings(doc):
                for bad in forbidden:
                    self.assertNotIn(bad, text, f"{label} catalog contains {bad!r} in {text!r}")
                    self.assertNotIn(bad.lower(), text.lower(), f"{label} catalog contains {bad!r} in {text!r}")

        index = ids.index(768)
        style = ultra_items[index]
        self.assertEqual(style["version"], "1.1")
        original, = r1["pluginConfigs"][0]["accessories"]
        self.assertEqual(style, dict(original, version="1.1"))

        def values(accessory):
            return [(c["iid"], c["initialValue"]) for s in accessory["services"]
                    for c in s["characteristics"]]

        self.assertEqual(values(standard_items[index]), [(770, "5Seater")])
        self.assertEqual(values(style), [(771, "DBX"), (770, "DBX"), (772, "DBX")])
        # Removing the S2 style override must restore the entire standard document.
        ultra_items[index] = standard_items[index]
        self.assertEqual(ultra, standard)

    @unittest.skipUnless(sys.platform=="linux","native CFLite fixture uses the target's Linux file semantics")
    def test_native_info_and_opack_config_share_each_control_and_range(self):
        area=ROOT/"src/kr-cpclimate"
        # The checked test kit supplies the C selector and the matching JNI library.
        java=jdk("java")
        with tempfile.TemporaryDirectory(prefix="dp-caf-") as temp:
            wd=Path(temp)
            exe=wd/"native"
            compile_host(ROOT / "tests/climate/cp_catalog_native.c", exe)
            harness=wd/"CatalogDump.java";harness.write_text(JAVA,encoding="utf-8")
            src=area/"java/kr/danpung/cpc"
            compile_java([ROOT / "src/kr-lanes/NativeFiles.java", src.parent / "dnative/DCarPlayBridge.java",
                          ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java",
                          *(src/(name+".java") for name in ("VsData","ClimateMap","AaClimateMap","DCoreCpMap",
                            "CpClimateCatalog","OpackCodec")),harness],wd/"classes")
            native = host_library("d-carplay", "DCarPlay")
            full=(1<<22)-1
            cases=[(0,0),(131071,127),(130975,0),(4194207,127),(full,127),(full,0)]+[(1<<n,85) for n in range(22)]
            for mask,steps in cases:
                with self.subTest(mask=mask,steps=steps):
                    args=[str(mask),str(steps)]
                    selected=plistlib.loads(subprocess.check_output([str(exe),*args],cwd=wd))
                    items=selected["pluginConfigs"][0]["accessories"]
                    info="".join(f"{a['iid']} {s['iid']} {c['iid']} {int(c.get('maximumValue',-1))} {c['format']} "
                                 f"{c['initialValue'] if c['type']==0x36000065 else '-'}\n"
                                 for a in items for s in a["services"] for c in s["characteristics"]).encode()
                    # stdout is an exact binary comparison. No shared VM performance
                    # buffer is needed for this short-lived catalog dump.
                    config=subprocess.check_output([java,"-XX:-UsePerfData","-Xcheck:jni","-cp",str(wd/"classes"),
                                                    "kr.danpung.cpc.CatalogDump",*args,native],cwd=wd)
                    self.assertEqual(info,config)
                    self.assertIn(b"768 769 770 ",info)
