"""관리 앱의 실제 CarPlay 요소 편집기를 호스트에서 눌러 저장·불러오기·미리보기를 확인한다."""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from build import compile_java, jdk

STUBS = {
    "android/content/DialogInterface.java": """package android.content;
public interface DialogInterface {
    interface OnClickListener { void onClick(DialogInterface dialog,int style); }
}""",
    "android/view/View.java": """package android.view;
public class View {
    public static final int VISIBLE=0, GONE=8;
    private int visibility=VISIBLE;
    private boolean enabled=true;
    public interface OnClickListener { void onClick(View v); }
    public void setVisibility(int value){visibility=value;} public int getVisibility(){return visibility;}
    public void setEnabled(boolean value){enabled=value;} public boolean isEnabled(){return enabled;}
}""",
    "android/widget/TextView.java": """package android.widget;
public class TextView extends android.view.View {
    private CharSequence text="";
    public void setText(CharSequence value){text=value;} public CharSequence getText(){return text;}
    public CharSequence description="";
    public void setContentDescription(CharSequence value){description=value;}
    public void setTextColor(int color){}
}""",
    "android/widget/Button.java": """package android.widget;
public class Button extends TextView {
    public android.view.View.OnClickListener handler;
    public void click(){if(isEnabled())handler.onClick(this);}
}""",
    "android/widget/LinearLayout.java": """package android.widget;
public class LinearLayout extends android.view.View {
    public static final int VERTICAL=1;
    public LinearLayout(){}
    public LinearLayout(Object context){}
    public void setOrientation(int orientation){}
    public void addView(android.view.View v,Object params){addView(v);}
    public final java.util.List<android.view.View> children=new java.util.ArrayList<android.view.View>();
    public void addView(android.view.View v){children.add(v);}
}""",
    "kr/danpung/manager/MainActivity.java": """package kr.danpung.manager;
import android.view.View;
import android.widget.*;
import java.util.List;
final class MainActivity {
    int saved=-1, slot;
    String spec;
    boolean overwrite;
    int presetColumns(){return 3;}
    void saveUserPreset(boolean cp,int index,String value,boolean exists){slot=index;spec=value;overwrite=exists;}
    void presetRow(LinearLayout p,Button load,Button save){p.addView(load);p.addView(save);}
    void chipLabel(Button b,String title,String hint,boolean active){b.setText((active?"✓ ":"")+title+" / "+hint);}
    Object weighted(int size,boolean whole){return new Object();}
    void stylePrimaryAction(Button b,boolean active){}
    void editorPanel(LinearLayout p,LinearLayout panel){p.addView(panel);}
    void previewGrid(LinearLayout p,LinearLayout[] cards,boolean compact){for(LinearLayout c:cards)p.addView(c);}
    LinearLayout sectionCard(LinearLayout p,String title){LinearLayout c=editorCard();p.addView(c);subHeading(c,title);return c;}
    Button plainButton(String label,View.OnClickListener handler){Button b=new Button();b.setText(label);b.handler=handler;return b;}
    void saveCarPlayLayout(int value){saved=value;}
    static String[] climateDraftNames(){return new String[]{"Driver","Balanced","Family","Smart","Maximum"};}
    static String smartClimateNote(StatusModel status){return "Threshold "+status.number("aa_seat_c",18);}
    static class DraftDialog {
        android.content.DialogInterface.OnClickListener items;
        DraftDialog setItems(String[] names,android.content.DialogInterface.OnClickListener item){items=item;return this;}
        DraftDialog setNegativeButton(String text,Object click){return this;}
        void show(){items.onClick(null,2);}
    }
    DraftDialog titledDialog(String title){return new DraftDialog();}
    LinearLayout editorCard(){return new LinearLayout();}
    TextView text(String value,int sp){TextView t=new TextView();t.setText(value);return t;}
    void note(LinearLayout p,String value){p.addView(text(value,14));}
    void subHeading(LinearLayout p,String value){p.addView(text(value,16));}
    void styleChipButton(Button b,boolean active){}
    LinearLayout adaptiveButtons(List<Button> buttons,int cols,int height){
        if(cols<1 || cols>4 || height<48)throw new AssertionError("touch grid");
        LinearLayout grid=new LinearLayout();for(Button b:buttons)grid.addView(b);return grid;
    }
}""",
}

DRIVER = """package kr.danpung.manager;
import android.view.View;
import android.widget.*;
final class CpEditorHostTest {
    static View find(View v,String text) {
        if(v.getVisibility()==View.GONE)return null;
        if(v instanceof TextView){
            TextView t=(TextView)v;
            if(t.getText().toString().equals(text)||t.description.equals(text)||t.getText().toString().startsWith(text+" / "))return v;
        }
        if(v instanceof LinearLayout)for(View child:((LinearLayout)v).children){View match=find(child,text);if(match!=null)return match;}
        return null;
    }
    static Button button(LinearLayout page,String label){
        View v=find(page,label);if(!(v instanceof Button))throw new AssertionError(label);return (Button)v;
    }
    static void require(boolean ok,String why){if(!ok)throw new AssertionError(why);}
    public static void main(String[] args){
        for(boolean compact:new boolean[]{true,false}){
            MainActivity host=new MainActivity();
            LinearLayout page=new LinearLayout();
            CarPlayClimateEditor editor=new CarPlayClimateEditor(host,page,compact);
            button(page,"▸ CarPlay 공조 요소 편집 · 17개 선택").click();
            require(!button(page,"다음 연결에 적용").isEnabled(),"no writes before status");
            StatusModel loaded=StatusModel.parse("cpcc_layout=v1:0\\ncpcc_detected=0\\ncpcc_caps=4194303\\ncc_layout=v3:stepper:-:-");
            editor.update(loaded,true,true);
            require(find(page,"표시할 공조 요소 없음")!=null,"empty preview");
            button(page,"자동 공조 / 기본").click();
            button(page,"다음 연결에 적용").click();
            require(host.saved==512,"CarPlay AUTO retains its v1 bit with an empty Android Auto layout");
            button(page,"내 프리셋 1에 저장").click();
            require(host.slot==1 && "v1:512".equals(host.spec),"CarPlay AUTO survives in a saved slot");
            button(page,"★ 한국형 추천").click();
            editor.update(loaded,true,false);
            require(!button(page,"다음 연결에 적용").isEnabled(),"busy guard");
            editor.update(loaded,true,true);
            button(page,"다음 연결에 적용").click();
            require(host.saved==CpClimateLayout.RECOMMENDED,"unsaved changes survive refresh");
            button(page,"저장값 되돌리기").click();
            require(find(page,"표시할 공조 요소 없음")!=null,"reload");
            button(page,"A/C / 기본").click();
            button(page,"동승석 온도 / 미탐지").click();
            require(find(page,"저장된 구성 0개 · 편집 중(미저장) · 선택 2개 (탐지됨 0 / 미탐지 1)")!=null,"2-state summary counts detected/undetected equipment");
            require(find(page,"동승석 온도 (미탐지)")!=null,"undetected item preserved in preview with tag");
            CarPlayClimateEditor old=editor;
            page=new LinearLayout();editor=new CarPlayClimateEditor(host,page,!compact);
            editor.restoreDraft(old);editor.update(loaded,true,true);
            button(page,"다음 연결에 적용").click();
            require(host.saved==17,"draft survives viewport change; preference and detection separate");
            editor.update(StatusModel.parse("cpcc_layout=v1:17\\ncpcc_detected=16"),true,true);
            require(!button(page,"다음 연결에 적용").isEnabled() && find(page,"동승석")!=null,"confirmed save and detected capability");
            require(find(page,"동승석 온도 선택됨 · 탐지됨")!=null && find(page,"동승석 온도 (미탐지)")==null,"detected equipment clears undetected tag");
            button(page,"전체 기능").click();
            button(page,"다음 연결에 적용").click();
            require(host.saved==4194303,"all hardware options present in storage");
            require(find(page,"뒷좌석 왼쪽 열선 선택됨 · 미탐지")!=null,"undetected rear seat stays selectable");
            require(find(page,"뒷좌석")!=null,"undetected rear seat shown in preview");
            editor.update(StatusModel.parse("cpcc_layout=v1:4194303\\ncpcc_detected=4166736"),true,true);
            require(find(page,"뒷좌석")!=null && button(page,"✓ 핸들 열선 / 탐지됨").isEnabled(),"steering and rear seat controls detected");
            editor.update(StatusModel.parse("cpcc_layout=v1:17\\ncpcc_caps=16"),true,true);
            require(find(page,"동승석 온도 선택됨 · 탐지됨")!=null,"fallback to cpcc_caps when cpcc_detected key is absent");
            button(page,"표준 기본").click();
            button(page,"다음 연결에 적용").click();
            require(host.saved==CpClimateLayout.DEFAULT,"explicit reset");
            button(page,"전체 해제").click();button(page,"다음 연결에 적용").click();
            require(host.saved==0,"zero persists");
            require(!button(page,"내 프리셋 2 / 비어 있음").isEnabled(),"empty slot cannot load");
            button(page,"내 프리셋 2에 저장").click();
            require(host.slot==2 && "v1:0".equals(host.spec) && !host.overwrite,"empty slot saves with one tap");
            editor.update(StatusModel.parse("cpcc_layout=v1:0\\ncpcc_preset_2=v1:17"),true,true);
            button(page,"내 프리셋 2").click();
            require(host.saved==0 && button(page,"다음 연결에 적용").isEnabled(),"slot load affects draft only");
            button(page,"내 프리셋 2에 덮어쓰기").click();
            require(host.slot==2 && "v1:17".equals(host.spec) && host.overwrite,"existing slot requests confirmation");
            require(button(page,"✓ 내 프리셋 2 / 현재 편집과 일치").isEnabled(),"matched slot highlighted");
            button(page,"다음 연결에 적용").click();
            require(host.saved==17,"loaded slot applied explicitly");
            StatusModel current=StatusModel.parse("cpcc_layout=v1:17\\ncpcc_winter=v1:0\\ncpcc_detected=262144\\naa_seat_c=20");
            editor.update(current,true,true);
            require(find(page,"겨울")==null && find(page,"여름")==null && find(page,"Threshold 20")!=null,"no seasonal selectors");
            button(page,"내 차량에 맞게 구성").click();
            require(host.saved==17,"draft only");
            button(page,"다음 연결에 적용").click();
            require((host.saved & (1<<18))!=0 && (host.saved & (1<<19))==0,"family uses known rear only");
            button(page,"전체 기능").click();
            button(page,"운전석 스마트 시트 / 열선 ↔ 통풍").click();
            button(page,"동승석 스마트 시트 / 열선 ↔ 통풍").click();
            button(page,"스마트 핸들 / 열선 ↔ MAX A/C").click();
            button(page,"다음 연결에 적용").click();
            int fixed=(1<<1)|(1<<17)|(1<<15)|(1<<16)|(1<<20)|(1<<21);
            require(host.saved==((CpClimateLayout.FULL & ~fixed)|CpClimateLayout.SMART),"smart replaces fixed only");
            button(page,"내 프리셋 1에 저장").click();
            require(host.spec.equals("v2:"+host.saved),"new format for user slot");
            button(page,"핸들 열선 / 미탐지").click();
            button(page,"최대 A/C / 기본").click();
            button(page,"다음 연결에 적용").click();
            require((host.saved & (1<<24))==0 && (host.saved & 2)!=0 && (host.saved & (1<<17))!=0,"both fixed alternatives can coexist");
        }
    }
}"""


class CarPlayEditorTest(unittest.TestCase):
    def test_shared_options_live_in_common_settings_only(self):
        src = ROOT / "toolchain/manager/app/src/kr/danpung/manager/MainActivity.java"
        body = src.read_text(encoding="utf-8")

        def page(name):
            return body.split("private void " + name + "(LinearLayout page) {", 1)[1].split("\n    }", 1)[0]

        for key in ("media_auto_popup", "switch_autoplay"):
            self.assertEqual(page("commonPage").count('"set ' + key + ' "'), 1)
            self.assertNotIn(key, page("carplayPage"))
        self.assertNotIn("always_lanes", body)
        self.assertNotIn("항상 차선 안내 표시", body)
        self.assertEqual(page("autoPage").count('choiceRow("aa_stock_lanes"'), 1)
        self.assertIn('new String[]{"off", "on", "estimate"}', page("autoPage"))
        self.assertEqual(page("autoPage").count('choiceRow("aa_roundabout"'), 1)
        for key in ("warn_guard", "boot_confirm"):
            self.assertEqual(page("commonPage").count('"set ' + key + ' "'), 1)
        self.assertEqual(page("commonPage").count("guidanceCard(page);"), 1)
        for key in ("arrival_hold", "tunnel_guide"):
            command = '"set ' + key + ' "'
            self.assertEqual(page("guidanceCard").count(command), 1)
            self.assertEqual(body.count(command), 1)
        self.assertNotIn("aa_stock_lanes", page("commonPage") + page("carplayPage"))
        # The shared filter editor reads the selection for previews, but only the AA tab can change it.
        self.assertEqual(body.count('choiceRow("aa_stock_lanes"'), 1)
        self.assertIn('status.get("aa_stock_lanes", "off")', page("guidanceCard"))
        common = page("commonPage")
        cards = [("미디어 · 오디오", "Media and audio"), ("화면 테마", "Display theme"),
                 ("근접 안내 전환 거리", "Close-up guidance"), ("거리 표시", "Distance display")]
        positions = [common.index(f'sectionCard(page, t("{ko}", "{en}"))') for ko, en in cards]
        self.assertEqual(positions, sorted(positions))
        self.assertEqual(common.count('choiceRow("cp_appearance"'), 1)
        self.assertNotIn('choiceRow("cp_appearance"', page("carplayPage"))
        self.assertIn("COMMON_TAB = 1", body)
        self.assertIn("내 프리셋은 모두 보존됩니다.", body)

    def test_actual_editor_buttons_and_status(self):
        source = ROOT / "toolchain/manager/app/src/kr/danpung/manager"
        with tempfile.TemporaryDirectory(prefix="danpung-cp-editor-") as tmp:
            temp = Path(tmp)
            paths = []
            for name, body in {**STUBS, "kr/danpung/manager/CpEditorHostTest.java": DRIVER}.items():
                path = temp / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(body.encode("utf-8"))
                paths.append(path)
            paths.extend(source / (name + ".java") for name in (
                "CarPlayClimateEditor", "UserPresetSlots", "DanpungColors", "CpClimateLayout", "StatusModel",
                "ClimateLayoutSpec", "Scenarios", "UiText", "ControlMessages"))
            classes = temp / "classes"
            compile_java(paths, classes)
            subprocess.run([jdk("java"), "-cp", str(classes), "kr.danpung.manager.CpEditorHostTest"], check=True)
