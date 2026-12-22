// SPDX-License-Identifier: GPL-3.0-or-later
// Vehicle asset and attribution: docs/technical/carplay-vehicle-demo.md.
package kr.danpung.manager;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ConfigurationInfo;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import static android.opengl.GLES20.*;

/** Independent head-unit view. No projection, vehicle commands, external assets or network access. */
final class IoniqView extends GLSurfaceView {
    // OpenX +X points forward and +Y points up. Match the 52-degree front three-quarter still.
    private static final float HOME = -142f;
    private static final long TURN_MS = 4000L;
    private final AtomicBoolean failed = new AtomicBoolean();
    private final Runnable onFailure;
    private volatile float angle = HOME;
    private boolean ready, spinning;
    private long start;
    private float startAngle, previousX;
    private int pointer = -1;

    IoniqView(Context c, Runnable onFailure) {
        super(c);
        this.onFailure = onFailure;
        try {
            ActivityManager am = (ActivityManager)c.getSystemService(Context.ACTIVITY_SERVICE);
            ConfigurationInfo info = am == null ? null : am.getDeviceConfigurationInfo();
            if (info == null || info.reqGlEsVersion < 0x20000) {
                getHolder().removeCallback(this);
                fail();
                return;
            }
            setEGLContextClientVersion(2);
            setRenderer(new Scene());
            ready = true;
            setRenderMode(RENDERMODE_WHEN_DIRTY);
        } catch (RuntimeException e) {
            if (!ready) getHolder().removeCallback(this);
            fail();
        }
    }

    private void fail() {
        if (failed.compareAndSet(false, true)) {
            new Handler(Looper.getMainLooper()).post(onFailure);
        }
    }

    // Only the UI thread owns the gesture and animation. The GL thread samples the last angle.
    private final Runnable turn = new Runnable() {
        @Override public void run() {
            if (!spinning || failed.get()) return;
            long elapsed = SystemClock.uptimeMillis() - start;
            spinning = elapsed < TURN_MS;
            angle = spinning ? startAngle + 360f * elapsed / TURN_MS : startAngle;
            requestRender();
            if (spinning) postOnAnimation(this);
        }
    };

    void spin(boolean enabled) {
        pointer = -1;
        removeCallbacks(turn);
        spinning = enabled && ready && !failed.get();
        if (spinning) {
            startAngle = angle % 360f;
            start = SystemClock.uptimeMillis();
            postOnAnimation(turn);
        }
    }

    void resetAngle() {
        spin(false);
        angle = HOME;
        if (ready && !failed.get()) requestRender();
    }

    @Override public void onPause() {
        spin(false);
        if (ready) super.onPause();
    }

    @Override public void onResume() {
        if (ready) super.onResume();
    }

    @Override protected void onDetachedFromWindow() {
        spin(false);
        super.onDetachedFromWindow();
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!ready || failed.get()) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                spin(false);
                pointer = event.getPointerId(0);
                previousX = event.getX(0);
                break;
            case MotionEvent.ACTION_MOVE:
                int index = event.findPointerIndex(pointer);
                if (index >= 0) {
                    float x = event.getX(index);
                    angle = (angle + (x - previousX) * 270f / Math.max(1, getWidth())) % 360f;
                    previousX = x;
                    requestRender();
                }
                break;
            case MotionEvent.ACTION_POINTER_UP:
                if (event.getPointerId(event.getActionIndex()) != pointer) break;
                // End the gesture rather than jumping to the other finger.
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                pointer = -1;
                break;
        }
        return true;
    }

    // One VBO and one 16-bit index buffer. Material RGB and surface response occupy four bytes.
    private static final int STRIDE = 28;
    private static final int VERTICES = 61194, INDICES = (37350 - 31) * 3;
    private static final class Model {
        final ByteBuffer vertices = ByteBuffer.allocateDirect(VERTICES * STRIDE).order(ByteOrder.nativeOrder());
        final ByteBuffer indices = ByteBuffer.allocateDirect(INDICES * 2).order(ByteOrder.nativeOrder());
        final JSONArray nodes, meshes, accessors, views, materials;
        final ByteBuffer bin;

        private static void require(boolean ok) throws IOException {
            if (!ok) throw new IOException("Unexpected IONIQ 5 asset");
        }

        // This is a loader for the packaged OpenX 20261015 GLB only. It has no URI resolver.
        Model(Context context) throws IOException, JSONException {
            int id = context.getResources().getIdentifier("ioniq5", "raw", context.getPackageName());
            require(id != 0);
            DataInputStream in = new DataInputStream(context.getResources().openRawResource(id));
            JSONObject gltf;
            try {
                require(in.readInt() == 0x676c5446 && Integer.reverseBytes(in.readInt()) == 2);
                int size = Integer.reverseBytes(in.readInt());
                int jsonSize = Integer.reverseBytes(in.readInt());
                require(size == 1735296 && jsonSize == 83880 && in.readInt() == 0x4a534f4e);
                byte[] json = new byte[jsonSize];
                in.readFully(json);
                gltf = new JSONObject(new String(json, "UTF-8"));
                int bytes = Integer.reverseBytes(in.readInt());
                require(bytes == size - 28 - jsonSize && in.readInt() == 0x42494e00);
                bin = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
                in.readFully(bin.array());
                require(in.read() == -1);
            } finally {
                in.close();
            }
            nodes = gltf.getJSONArray("nodes");
            meshes = gltf.getJSONArray("meshes");
            accessors = gltf.getJSONArray("accessors");
            views = gltf.getJSONArray("bufferViews");
            materials = gltf.getJSONArray("materials");
            require(nodes.length() == 101 && meshes.length() == 44 && materials.length() == 30);
            JSONArray roots = gltf.getJSONArray("scenes").getJSONObject(0).getJSONArray("nodes");
            float[] identity = new float[16];
            Matrix.setIdentityM(identity, 0);
            require(roots.length() == 1);
            node(roots.getInt(0), identity, 0);
            require(vertices.position() == vertices.capacity() && indices.position() == indices.capacity());
            vertices.flip();
            indices.flip();
        }

        // This export has only rigid local transforms. Bake positions and normals once at upload.
        private void node(int id, float[] parent, int depth) throws JSONException, IOException {
            require(depth < 16);
            JSONObject n = nodes.getJSONObject(id);
            require(!n.has("scale") && !n.has("matrix"));
            float[] world = parent;
            JSONArray q = n.optJSONArray("rotation"), t = n.optJSONArray("translation");
            if (q != null || t != null) {
                float[] local = new float[16];
                Matrix.setIdentityM(local, 0);
                if (q != null) {
                    float x = (float)q.getDouble(0), y = (float)q.getDouble(1);
                    float z = (float)q.getDouble(2), w = (float)q.getDouble(3);
                    local[0] = 1-2*(y*y+z*z); local[4] = 2*(x*y-z*w); local[8] = 2*(x*z+y*w);
                    local[1] = 2*(x*y+z*w); local[5] = 1-2*(x*x+z*z); local[9] = 2*(y*z-x*w);
                    local[2] = 2*(x*z-y*w); local[6] = 2*(y*z+x*w); local[10] = 1-2*(x*x+y*y);
                }
                if (t != null) for (int i = 0; i < 3; i++) local[12+i] = (float)t.getDouble(i);
                world = new float[16];
                Matrix.multiplyMM(world, 0, parent, 0, local, 0);
            }
            if (n.has("mesh")) {
                JSONArray parts = meshes.getJSONObject(n.getInt("mesh")).getJSONArray("primitives");
                for (int i = 0; i < parts.length(); i++) primitive(parts.getJSONObject(i), world);
            }
            JSONArray children = n.optJSONArray("children");
            if (children != null) {
                for (int i = 0; i < children.length(); i++) node(children.getInt(i), world, depth + 1);
            }
        }

        private int offset(JSONObject a, int count, boolean scalar) throws IOException, JSONException {
            require(count > 0 && count <= INDICES && a.getInt("count") == count);
            require(a.getInt("componentType") == (scalar ? GL_UNSIGNED_SHORT : GL_FLOAT));
            require(a.getString("type").equals(scalar ? "SCALAR" : "VEC3"));
            JSONObject v = views.getJSONObject(a.getInt("bufferView"));
            int start = v.getInt("byteOffset"), bytes = count * (scalar ? 2 : 12);
            require(v.getInt("buffer") == 0 && v.getInt("byteLength") == bytes && start >= 0
                    && start <= bin.limit() - bytes && !v.has("byteStride") && !a.has("byteOffset"));
            return start;
        }

        private void primitive(JSONObject p, float[] m) throws IOException, JSONException {
            require(p.optInt("mode", 4) == GL_TRIANGLES);
            JSONObject attr = p.getJSONObject("attributes");
            JSONObject pos = accessors.getJSONObject(attr.getInt("POSITION"));
            JSONObject normals = accessors.getJSONObject(attr.getInt("NORMAL"));
            JSONObject idx = accessors.getJSONObject(p.getInt("indices"));
            int count = pos.getInt("count"), length = idx.getInt("count");
            int a = offset(pos, count, false), b = offset(normals, count, false);
            int c = offset(idx, length, true);
            int base = vertices.position() / STRIDE;
            require(count <= VERTICES - base && length % 3 == 0);
            String material = materials.getJSONObject(p.getInt("material")).getString("name");
            int color = finish(material);
            for (int i = 0; i < count; i++, a += 12, b += 12) {
                float x = bin.getFloat(a), y = bin.getFloat(a+4), z = bin.getFloat(a+8);
                float u = bin.getFloat(b), v = bin.getFloat(b+4), w = bin.getFloat(b+8);
                vertices.putFloat(m[0]*x+m[4]*y+m[8]*z+m[12]);
                vertices.putFloat(m[1]*x+m[5]*y+m[9]*z+m[13]);
                vertices.putFloat(m[2]*x+m[6]*y+m[10]*z+m[14]);
                vertices.putFloat(m[0]*u+m[4]*v+m[8]*w);
                vertices.putFloat(m[1]*u+m[5]*v+m[9]*w);
                vertices.putFloat(m[2]*u+m[6]*v+m[10]*w);
                vertices.put((byte)(color >> 16)).put((byte)(color >> 8)).put((byte)color).put((byte)(color >> 24));
            }
            // The two transparent headlight covers would completely obscure the pixel lamps
            // in an opaque pass. Omit just those 31 triangles, retaining the lamps and housing.
            if ("Lens_Smoked".equals(material)) {
                require(length == 93);
                return;
            }
            require(length <= indices.remaining()/2);
            for (int i = 0; i < length; i++, c += 2) {
                int index = bin.getShort(c) & 65535;
                require(index < count);
                indices.putShort((short)(base + index));
            }
        }
    }

    // 0xGGRRGGBB. GG is gloss, with the top end reserved for the illuminated pixel lamps.
    private static int finish(String name) {
        if ("Body".equals(name)) return 0xa596cde8;
        if ("Body_Glass".equals(name)) return 0xce122233;
        if ("Mirror_Glass".equals(name)) return 0xe795b3c4;
        if ("Chrome".equals(name)) return 0xe9c5d6de;
        if ("Chrome_Satin".equals(name)) return 0xb098aebf;
        if ("Garnish_Silver".equals(name)) return 0xa9909ca6;
        if ("Trim_Grey".equals(name)) return 0x81444c59;
        if ("Black_Gloss".equals(name)) return 0x97141a20;
        if ("Black_Plastic".equals(name)) return 0x271f252b;
        if ("Tire".equals(name)) return 0x161c2026;
        if ("Rim_Machined".equals(name)) return 0xd5c7d6e0;
        if ("Rim_Aero".equals(name)) return 0x48333840;
        if ("Brake_Disc".equals(name)) return 0x555d676d;
        if ("License_Plate_White".equals(name)) return 0x39d6dce5;
        if ("License_Plate_Blue".equals(name)) return 0x36294ca8;
        if ("Lamp_Red".equals(name)) return 0xffff4234;
        if ("Reflector_Red".equals(name)) return 0xc790150d;
        if ("Lamp_Amber".equals(name)) return 0xdff09030;
        if ("Pixel_Clear".equals(name)) return 0xf6aabdc7;
        if ("Lamp_White".equals(name)) return 0xfff2ffff;
        if ("Lamp_Projector".equals(name)) return 0xe87f9db0;
        if ("White_Matte".equals(name)) return 0x31b3bcc3;
        return 0x29161b20;
    }

    private static final String BODY_VS =
            "attribute vec3 pos, normal; attribute vec4 finish;\n" +
            "uniform mat4 view, projection; varying mediump vec3 n, p; varying lowp vec4 surface;\n" +
            "void main(){ vec4 v=view*vec4(pos,1.0); p=v.xyz; n=mat3(view)*normal;\n" +
            " surface=finish; gl_Position=projection*v; }\n";

    // A cool studio, two reflected softboxes and a narrow edge strip.
    private static final String BODY_FS =
            "precision mediump float; varying vec3 n, p; varying lowp vec4 surface;\n" +
            "void main(){\n" +
            " vec3 N=normalize(n), V=normalize(-p); if(dot(N,V)<0.0) N=-N;\n" +
            " vec3 R=reflect(-V,N); float g=surface.a;\n" +
            " float key=max(0.0,dot(N,vec3(-0.61,0.68,0.40)));\n" +
            " float fill=max(0.0,dot(N,vec3(0.84,0.38,0.39)));\n" +
            " float rim=1.0-clamp(dot(N,V),0.0,1.0); rim*=rim;\n" +
            " float sky=smoothstep(-0.05,0.86,R.y);\n" +
            " float strip=(1.0-smoothstep(0.02,0.105,abs(R.y-0.21)))*smoothstep(-0.82,-0.12,R.z);\n" +
            " float box=smoothstep(0.77,1.0,dot(R,vec3(-0.58,0.71,0.40)));\n" +
            " float edge=smoothstep(0.88,1.0,dot(R,vec3(0.60,0.43,-0.67)));\n" +
            " float card=1.0-smoothstep(0.04,0.27,abs(R.x+0.36*R.y+0.25));\n" +
            " float glass=1.0-smoothstep(0.005,0.02,abs(g-0.808));\n" +
            " float height=0.9793*p.y + 0.2023*(p.z+10.824);\n" +
            " float bounce=smoothstep(-0.6,0.45,height);\n" +
            " vec3 base=surface.rgb*(0.37+0.37*key+0.24*fill+0.09*sky+0.06*N.y+0.18*bounce);\n" +
            " vec3 spec=g*g*(vec3(0.74,0.89,1.0)*(0.18*sky+0.38*strip+0.73*edge+0.51*rim)\n" +
            "             + vec3(1.0,0.97,0.94)*(0.84*box+0.23*card));\n" +
            " vec3 color=base+spec;\n" +
            " float streak=1.0-smoothstep(0.01,0.16,abs(0.28*p.x+R.x*0.32+height-0.67));\n" +
            " vec3 tint=vec3(0.012,0.022,0.032)+vec3(0.060,0.102,0.152)*\n" +
            "    (smoothstep(0.10,0.85,height)+0.28*R.x+0.68*streak);\n" +
            " color=mix(color,tint+spec*0.62,glass);\n" +
            " color-=0.65*max(vec3(0.0),color-vec3(0.82));\n" +
            " gl_FragColor=vec4(mix(color,surface.rgb,smoothstep(0.93,0.96,g)),1.0); }\n";

    private static final String FLOOR_VS =
            "attribute vec2 pos; uniform vec2 extent; varying mediump vec2 plane;\n" +
            "void main(){ plane=pos*extent; gl_Position=vec4(pos,0.0,1.0); }\n";

    // Ray-plane intersection followed by an inverse turn keeps the contact shadow under the tires.
    private static final String FLOOR_FS =
            "precision mediump float; varying vec2 plane; uniform vec2 turn;\n" +
            "void main(){\n" +
            " vec3 c=vec3(0.027,0.060,0.100)+vec3(0.036,0.145,0.162)*\n" +
            "   (1.0-smoothstep(0.0,4.7,length(plane*vec2(0.81,1.27)-vec2(0.0,0.43))));\n" +
            " float t=2.950/max(0.5,2.190-plane.y*0.9793);\n" +
            " vec2 hit=vec2(plane.x*t,0.9793*10.824*(1.0-t)-0.2023*plane.y*t);\n" +
            " vec2 q=mat2(turn.x,turn.y,-turn.y,turn.x)*hit;\n" +
            " float shade=1.0-smoothstep(0.2,1.6,length(max(abs(q)-vec2(1.47,0.31),0.0)));\n" +
            " float wheels=1.0-smoothstep(0.0,0.47,length(abs(q+vec2(0.052,0.0))-vec2(1.51,0.77)));\n" +
            " c+=vec3(0.022,0.055,0.075)*(1.0-smoothstep(0.0,2.5,abs(plane.y+0.61)));\n" +
            " gl_FragColor=vec4(c*(1.0-0.83*shade)*(1.0-0.68*wheels),1.0); }\n";

    private static int shader(int type, String source) throws IOException {
        int shader = glCreateShader(type);
        glShaderSource(shader, source);
        glCompileShader(shader);
        int[] status = new int[1];
        glGetShaderiv(shader, GL_COMPILE_STATUS, status, 0);
        if (status[0] != GL_TRUE) {
            glDeleteShader(shader);
            throw new IOException("Vehicle shader compilation");
        }
        return shader;
    }

    private static int program(String vs, String fs) throws IOException {
        int vertex = shader(GL_VERTEX_SHADER, vs), fragment = shader(GL_FRAGMENT_SHADER, fs);
        int program = glCreateProgram();
        glAttachShader(program, vertex);
        glAttachShader(program, fragment);
        glBindAttribLocation(program, 0, "pos");
        glBindAttribLocation(program, 1, "normal");
        glBindAttribLocation(program, 2, "finish");
        glLinkProgram(program);
        glDeleteShader(vertex);
        glDeleteShader(fragment);
        int[] status = new int[1];
        glGetProgramiv(program, GL_LINK_STATUS, status, 0);
        if (status[0] != GL_TRUE) {
            glDeleteProgram(program);
            throw new IOException("Vehicle shader link");
        }
        return program;
    }

    private final class Scene implements Renderer {
        private final int[] buffers = new int[2];
        private final float[] view = new float[16], projection = new float[16];
        private final FloatBuffer triangle = ByteBuffer.allocateDirect(24)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        private int body, floor, uView, uProjection, uExtent, uTurn;
        private float radiusX, radiusY;
        private boolean drewModel;

        @Override public void onSurfaceCreated(GL10 unused, EGLConfig config) {
            if (failed.get()) return;
            try {
                body = program(BODY_VS, BODY_FS);
                floor = program(FLOOR_VS, FLOOR_FS);
                uView = glGetUniformLocation(body, "view");
                uProjection = glGetUniformLocation(body, "projection");
                uExtent = glGetUniformLocation(floor, "extent");
                uTurn = glGetUniformLocation(floor, "turn");
                triangle.clear();
                triangle.put(new float[]{-1,-1, 3,-1, -1,3});
                triangle.flip();
                Model asset = new Model(getContext());
                glGenBuffers(2, buffers, 0);
                glBindBuffer(GL_ARRAY_BUFFER, buffers[0]);
                glBufferData(GL_ARRAY_BUFFER, asset.vertices.limit(), asset.vertices, GL_STATIC_DRAW);
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, buffers[1]);
                glBufferData(GL_ELEMENT_ARRAY_BUFFER, asset.indices.limit(), asset.indices, GL_STATIC_DRAW);
                glEnableVertexAttribArray(0);
                if (glGetError() != GL_NO_ERROR) fail();
            } catch (IOException e) {
                fail();
            } catch (JSONException e) {
                fail();
            } catch (RuntimeException e) {
                fail();
            } catch (OutOfMemoryError e) {
                fail();
            }
        }

        @Override public void onSurfaceChanged(GL10 unused, int w, int h) {
            if (failed.get() || w <= 0 || h <= 0) return;
            glViewport(0, 0, w, h);
            float scale = Math.max(2.80f/w, 1.55f/h);
            radiusX = w * scale;
            radiusY = h * scale;
            float x = radiusX * 5f / 10.824f, y = radiusY * 5f / 10.824f;
            Matrix.frustumM(projection, 0, -x, x, -y, y, 5f, 16f);
        }

        @Override public void onDrawFrame(GL10 unused) {
            if (failed.get() || radiusX <= 0f || radiusY <= 0f) return;
            float yaw = angle;
            Matrix.setIdentityM(view, 0);
            Matrix.translateM(view, 0, 0f, 0f, -10.824f);
            Matrix.rotateM(view, 0, 11.67f, 1f, 0f, 0f);
            Matrix.rotateM(view, 0, yaw, 0f, 1f, 0f);
            Matrix.translateM(view, 0, 0f, -0.76f, 0f);
            glClear(GL_DEPTH_BUFFER_BIT);
            glDisable(GL_DEPTH_TEST);
            glUseProgram(floor);
            glUniform2f(uExtent, radiusX, radiusY);
            glUniform2f(uTurn, view[0], view[8]);
            glBindBuffer(GL_ARRAY_BUFFER, 0);
            glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, triangle);
            glDrawArrays(GL_TRIANGLES, 0, 3);

            glEnable(GL_DEPTH_TEST);
            glUseProgram(body);
            glUniformMatrix4fv(uProjection, 1, false, projection, 0);
            glUniformMatrix4fv(uView, 1, false, view, 0);
            glBindBuffer(GL_ARRAY_BUFFER, buffers[0]);
            glVertexAttribPointer(0, 3, GL_FLOAT, false, STRIDE, 0);
            glVertexAttribPointer(1, 3, GL_FLOAT, false, STRIDE, 12);
            glVertexAttribPointer(2, 4, GL_UNSIGNED_BYTE, true, STRIDE, 24);
            glEnableVertexAttribArray(1);
            glEnableVertexAttribArray(2);
            glDrawElements(GL_TRIANGLES, INDICES, GL_UNSIGNED_SHORT, 0);
            glDisableVertexAttribArray(1);
            glDisableVertexAttribArray(2);
            if (glGetError() != GL_NO_ERROR) fail();
            else if (!drewModel) {
                drewModel = true;
                android.util.Log.i("DanpungClimate", "cpvehicle v=1 ev=8 lane=0 kind=5 flags=0");
            }
        }
    }
}
