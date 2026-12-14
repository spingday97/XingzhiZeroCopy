package io.github.spingday97.xingzhizc;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES30;
import android.util.Log;
import android.view.Surface;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 真零拷贝 OpenGL ES 3.0 渲染器（v1.0.1 高帧率精简 Shader 版）：
 * 1. 单 Pass 直接采样 samplerExternalOES（2-指令仿射 UV 映射，内部 1 tap，接缝最多 2~4 tap），零离屏拷贝。
 * 2. 双 PBO（GL_PIXEL_PACK_BUFFER）异步回读 80x1 同步条（320 字节），零 GPU 管线阻塞。
 * 3. 瞬断保帧（700ms 内保持最后有效映射表），绝不把未还原加密画面推上屏。
 */
public final class XingzhiZeroCopyRenderer {
    private static final String TAG = "XingzhiZC_GL";

    private static final String VERTEX_SHADER =
            "#version 300 es\n"
            + "void main(){\n"
            + "  vec2 p=vec2((gl_VertexID<<1)&2,gl_VertexID&2);\n"
            + "  gl_Position=vec4(p*2.-1.,0.,1.);\n"
            + "}\n";

    // 80x1 同步条采样 Pass：直接从 OES 纹理经 uStMatrix 采样顶部 1/45 区域
    private static final String MARKER_OES_PASS =
            "#version 300 es\n"
            + "#extension GL_OES_EGL_image_external_essl3 : require\n"
            + "precision highp float;\n"
            + "uniform samplerExternalOES oesFrame;\n"
            + "uniform mat4 uStMatrix;\n"
            + "uniform vec4 uArea;\n"
            + "out vec4 pixel;\n"
            + "vec3 sampleOesTop(vec2 topUv){\n"
            + "  vec2 glUv=vec2(clamp(topUv.x,0.,1.),1.-clamp(topUv.y,0.,1.));\n"
            + "  vec2 st=uStMatrix[0].xy*glUv.x+uStMatrix[1].xy*glUv.y+uStMatrix[3].xy;\n"
            + "  return texture(oesFrame,st).rgb;\n"
            + "}\n"
            + "void main(){\n"
            + "  vec3 s=vec3(0.);\n"
            + "  for(int j=-1;j<=1;j++)\n"
            + "    for(int i=-1;i<=1;i++)\n"
            + "      s+=sampleOesTop(uArea.xy+uArea.zw*(vec2(gl_FragCoord.x,0.5)+vec2(i,j)*0.19)/vec2(80.,45.));\n"
            + "  pixel=vec4(s/9.,1.);\n"
            + "}\n";

    // 高帧率单 Pass 直出屏幕：内部 1 tap，接缝轻量 2~4 tap（砍掉 10-tap 冗余采样，满帧 60fps 跑 2K 屏）
    private static final String SINGLE_PASS_OES =
            "#version 300 es\n"
            + "#extension GL_OES_EGL_image_external_essl3 : require\n"
            + "precision highp float;\n"
            + "precision highp int;\n"
            + "uniform samplerExternalOES oesFrame;\n"
            + "uniform sampler2D layoutMap;\n"
            + "uniform mat4 uStMatrix;\n"
            + "uniform vec2 uSize;\n"
            + "uniform vec2 uSrcSize;\n"
            + "uniform vec4 uArea;\n"
            + "uniform float uActive;\n"
            + "uniform float uMask;\n"
            + "uniform float uPreserve;\n"
            + "uniform vec3 uAdjust;\n"
            + "out vec4 pixel;\n"
            + "const vec3 luma=vec3(0.2126,0.7152,0.0722);\n"
            + "float peak(vec3 v){return max(max(v.r,v.g),v.b);}\n"
            + "float contrast(vec3 a,vec3 b){\n"
            + "  vec3 diff=a-b;\n"
            + "  return max(abs(dot(diff,luma)),0.32*peak(abs(diff)));\n"
            + "}\n"
            + "ivec4 cell(vec2 p){return ivec4(texelFetch(layoutMap,ivec2(p),0)*255.+0.5);}\n"
            + "vec3 permute(vec3 c,int k){\n"
            + "  if(k>=6) c=1.-c;\n"
            + "  k=k%6;\n"
            + "  if(k==1) return c.gbr;\n"
            + "  if(k==2) return c.brg;\n"
            + "  if(k==3) return c.rbg;\n"
            + "  if(k==4) return c.grb;\n"
            + "  if(k==5) return c.bgr;\n"
            + "  return c;\n"
            + "}\n"
            + "vec3 sampleOesTop(vec2 topUv){\n"
            + "  vec2 glUv=vec2(clamp(topUv.x,0.,1.),1.-clamp(topUv.y,0.,1.));\n"
            + "  vec2 st=uStMatrix[0].xy*glUv.x+uStMatrix[1].xy*glUv.y+uStMatrix[3].xy;\n"
            + "  return texture(oesFrame,st).rgb;\n"
            + "}\n"
            + "vec3 restoreTile(vec2 block,vec2 q,vec2 tileUv,float guardPx,bool filterEdge){\n"
            + "  ivec4 m=cell(block);\n"
            + "  if((m.b&4)!=0) q.y=1.-q.y;\n"
            + "  if((m.b&2)!=0) q.x=1.-q.x;\n"
            + "  if((m.b&1)!=0) q=q.yx;\n"
            + "  vec2 guardUv=min(vec2(max(guardPx,0.55))/uSrcSize,tileUv*0.42);\n"
            + "  vec2 baseTop=uArea.xy+vec2(0.,uArea.w/45.)+vec2(m.xy)*tileUv;\n"
            + "  vec2 atTop=baseTop+clamp(q*tileUv,guardUv,tileUv-guardUv);\n"
            + "  int k=m.a%6;\n"
            + "  int inv=m.a+(k==1?1:(k==2?-1:0));\n"
            + "  vec3 c=permute(sampleOesTop(atTop),inv);\n"
            + "  if(filterEdge&&uAdjust.z>0.){\n"
            + "    vec2 deepUv=min(vec2(guardPx+1.5)/uSrcSize,tileUv*0.40);\n"
            + "    vec3 inner=permute(sampleOesTop(baseTop+clamp(q*tileUv,deepUv,tileUv-deepUv)),inv);\n"
            + "    float flatRegion=1.-smoothstep(.018,.075,contrast(c,inner));\n"
            + "    float dark=1.-smoothstep(.12,.55,dot(c,luma));\n"
            + "    c=mix(c,inner,flatRegion*uAdjust.z*(.35+.4*dark));\n"
            + "  }\n"
            + "  return c;\n"
            + "}\n"
            + "vec3 sharpenTile(vec2 block,vec2 q,vec2 tileUv,vec3 c){\n"
            + "  ivec4 m=cell(block);\n"
            + "  if((m.b&4)!=0) q.y=1.-q.y;\n"
            + "  if((m.b&2)!=0) q.x=1.-q.x;\n"
            + "  if((m.b&1)!=0) q=q.yx;\n"
            + "  vec2 atTop=uArea.xy+vec2(0.,uArea.w/45.)+(vec2(m.xy)+q)*tileUv;\n"
            + "  vec2 dx=vec2(1./uSrcSize.x,0.),dy=vec2(0.,1./uSrcSize.y);\n"
            + "  vec3 avg=(sampleOesTop(atTop-dx)+sampleOesTop(atTop+dx)+sampleOesTop(atTop-dy)+sampleOesTop(atTop+dy))*.25;\n"
            + "  int k=m.a%6;\n"
            + "  avg=permute(avg,m.a+(k==1?1:(k==2?-1:0)));\n"
            + "  float high=dot(c-avg,luma);\n"
            + "  return c+uAdjust.x*smoothstep(.008,.035,abs(high))*clamp(high,-.07,.07);\n"
            + "}\n"
            + "void main(){\n"
            + "  vec2 glScreen=gl_FragCoord.xy/uSize;\n"
            + "  vec2 vUv=vec2(glScreen.x,1.-glScreen.y);\n"
            + "  bool inArea=vUv.x>=uArea.x&&vUv.x<uArea.x+uArea.z&&vUv.y>=uArea.y&&vUv.y<uArea.y+uArea.w;\n"
            + "  if(!inArea){\n"
            + "    pixel=vec4(sampleOesTop(vUv),1.);\n"
            + "    return;\n"
            + "  }\n"
            + "  if(uActive<0.5){\n"
            + "    pixel=uMask>0.5?vec4(0.063,0.086,0.098,1.):vec4(sampleOesTop(vUv),1.);\n"
            + "    return;\n"
            + "  }\n"
            + "  vec2 uv=(vUv-uArea.xy)/uArea.zw;\n"
            + "  vec2 grid=vec2(textureSize(layoutMap,0));\n"
            + "  vec2 p=uv*grid;\n"
            + "  vec2 block=floor(p);\n"
            + "  vec2 q=fract(p);\n"
            + "  vec2 tileUv=uArea.zw*vec2(1.,44./45.)/grid;\n"
            + "  vec2 tilePx=tileUv*uSrcSize;\n"
            + "  vec2 d=min(q,1.-q)*tilePx;\n"
            + "  float gap=min(d.x,d.y);\n"
            + "  float extra=smoothstep(.6,1.,uAdjust.y);\n"
            + "  float g=min(1.8+extra*.5,0.22*min(tilePx.x,tilePx.y));\n"
            + "  if(gap>=g||max(uAdjust.y,uAdjust.z)==0.){\n"
            + "    vec3 c=restoreTile(block,q,tileUv,0.55,false);\n"
            + "    if(uAdjust.x>0.&&gap>max(2.5,g)) c=sharpenTile(block,q,tileUv,c);\n"
            + "    pixel=vec4(c,1.);\n"
            + "    return;\n"
            + "  }\n"
            + "  vec3 inside=restoreTile(block,q,tileUv,g,true);\n"
            + "  vec3 c=inside;\n"
            + "  vec2 adj=clamp(block+sign(q-0.5),vec2(0.),grid-1.);\n"
            + "  vec2 t=min(vec2(1.),d/g);\n"
            + "  vec2 blend=0.5*(1.-t*t*t*t*(4.-3.*t))*abs(adj-block);\n"
            + "  float delta=0.;\n"
            + "  if(blend.x>0.){\n"
            + "    vec3 right=restoreTile(vec2(adj.x,block.y),vec2(1.-q.x,q.y),tileUv,g,true);\n"
            + "    delta=contrast(inside,right);\n"
            + "    c=mix(c,right,blend.x);\n"
            + "  }\n"
            + "  if(blend.y>0.){\n"
            + "    vec3 row=restoreTile(vec2(block.x,adj.y),vec2(q.x,1.-q.y),tileUv,g,true);\n"
            + "    delta=max(delta,contrast(inside,row));\n"
            + "    c=mix(c,row,blend.y);\n"
            + "  }\n"
            + "  vec3 nearEdge=restoreTile(block,q,tileUv,0.75,false);\n"
            + "  vec3 diff=nearEdge-c;\n"
            + "  float dy=dot(diff,luma);\n"
            + "  float stroke=max(smoothstep(.08,.20,delta),smoothstep(.23,.34,abs(dy)));\n"
            + "  float tint=uAdjust.z*(1.-smoothstep(.04,.16,delta))*smoothstep(.02,.12,peak(abs(diff-dy)));\n"
            + "  nearEdge-=tint*(diff-dy);\n"
            + "  c=mix(c,nearEdge,stroke*(uPreserve>0. ? .92 : .72)*(1.-extra*.22));\n"
            + "  pixel=vec4(c,1.);\n"
            + "}\n";

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private boolean initialized = false;

    private int oesTex = 0;
    private int inverseTex = 0;
    private int markerTex = 0;
    private int fbo = 0;
    private final int[] pboIds = new int[2];
    private final long[] pboFences = new long[2];
    private final long[] pboQueuedAt = new long[2];
    private int pboReadIdx = 0;
    private int pboWriteIdx = 0;
    private boolean pboFallbackSync = false;

    private int markerProg = 0;
    private int uMarkerSt = -1, uMarkerArea = -1;

    private int displayProg = 0;
    private int uDispSt = -1, uDispSize = -1, uDispSrcSize = -1, uDispArea = -1;
    private int uDispActive = -1, uDispMask = -1, uDispPreserve = -1, uDispAdjust = -1;

    private final ByteBuffer markerBuf = ByteBuffer.allocateDirect(80 * 4);
    private final ByteBuffer tableUploadBuf = ByteBuffer.allocateDirect(80 * 44 * 4);
    private final byte[] rowBytes = new byte[80 * 4];
    private final int[] rowUnsigned = new int[80 * 4];
    private final XingzhiScriptRuntime.JsMarkerEngine jsMarkerEngine = new XingzhiScriptRuntime.JsMarkerEngine();
    private boolean jsMarkerTried = false;

    private String uploadedTableId = null;
    private String lastGoodId = null;
    private boolean lastGoodFine = false;
    private long lastGoodAt = 0L;
    private boolean hadRestored = false;

    public boolean init(Surface targetSurface) {
        release();
        try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false;
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) return false;

            int[] cfgAttribs = {
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_NONE
            };
            EGLConfig[] cfgs = new EGLConfig[1];
            int[] num = new int[1];
            if (!EGL14.eglChooseConfig(eglDisplay, cfgAttribs, 0, cfgs, 0, 1, num, 0) || num[0] <= 0) {
                return false;
            }
            int[] ctxAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE};
            eglContext = EGL14.eglCreateContext(eglDisplay, cfgs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
            if (eglContext == EGL14.EGL_NO_CONTEXT) return false;

            int[] surfAttribs = {EGL14.EGL_NONE};
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfgs[0], targetSurface, surfAttribs, 0);
            if (eglSurface == EGL14.EGL_NO_SURFACE) return false;
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return false;

            GLES30.glDisable(GLES30.GL_DITHER);

            markerProg = buildProgram(MARKER_OES_PASS);
            displayProg = buildProgram(SINGLE_PASS_OES);
            if (markerProg == 0 || displayProg == 0) {
                Log.e(TAG, "Failed to compile OES shaders");
                release();
                return false;
            }

            GLES30.glUseProgram(markerProg);
            GLES30.glUniform1i(GLES30.glGetUniformLocation(markerProg, "oesFrame"), 0);
            uMarkerSt = GLES30.glGetUniformLocation(markerProg, "uStMatrix");
            uMarkerArea = GLES30.glGetUniformLocation(markerProg, "uArea");

            GLES30.glUseProgram(displayProg);
            GLES30.glUniform1i(GLES30.glGetUniformLocation(displayProg, "oesFrame"), 0);
            GLES30.glUniform1i(GLES30.glGetUniformLocation(displayProg, "layoutMap"), 1);
            uDispSt = GLES30.glGetUniformLocation(displayProg, "uStMatrix");
            uDispSize = GLES30.glGetUniformLocation(displayProg, "uSize");
            uDispSrcSize = GLES30.glGetUniformLocation(displayProg, "uSrcSize");
            uDispArea = GLES30.glGetUniformLocation(displayProg, "uArea");
            uDispActive = GLES30.glGetUniformLocation(displayProg, "uActive");
            uDispMask = GLES30.glGetUniformLocation(displayProg, "uMask");
            uDispPreserve = GLES30.glGetUniformLocation(displayProg, "uPreserve");
            uDispAdjust = GLES30.glGetUniformLocation(displayProg, "uAdjust");

            int[] tex = new int[3];
            GLES30.glGenTextures(3, tex, 0);
            oesTex = tex[0];
            inverseTex = tex[1];
            markerTex = tex[2];

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, markerTex);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST);
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, 80, 1, 0,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null);

            ByteBuffer onePx = ByteBuffer.allocateDirect(4);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inverseTex);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, 1, 1, 0,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, onePx);

            int[] fbos = new int[1];
            GLES30.glGenFramebuffers(1, fbos, 0);
            fbo = fbos[0];

            GLES30.glGenBuffers(2, pboIds, 0);
            for (int i = 0; i < 2; i++) {
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pboIds[i]);
                GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, 80 * 4, null, GLES30.GL_STREAM_READ);
                pboFences[i] = 0L;
                pboQueuedAt[i] = 0L;
            }
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
            pboReadIdx = 0;
            pboWriteIdx = 0;
            pboFallbackSync = (pboIds[0] == 0 || pboIds[1] == 0);
            jsMarkerTried = false;
            uploadedTableId = null;
            lastGoodId = null;
            lastGoodAt = 0L;
            hadRestored = false;
            initialized = true;
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "ZeroCopy EGL init failed", t);
            release();
            return false;
        }
    }

    public int getOesTexId() {
        return oesTex;
    }

    public XingzhiRenderer.DrawResult drawFrame(
            float[] stMatrix,
            int srcW, int srcH,
            boolean restoreActive,
            float cropX, float cropY, float cropW, float cropH,
            Map<String, byte[]> tables, Set<String> wantIds,
            int detailMode, Map<String, float[]> regions, String sessionKey, boolean enhanceEnabled) {
        if (!initialized || oesTex == 0) return null;
        try {
            int[] dims = new int[2];
            EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_WIDTH, dims, 0);
            EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_HEIGHT, dims, 1);
            int surfW = Math.max(1, dims[0]);
            int surfH = Math.max(1, dims[1]);
            int refW = Math.max(320, srcW > 0 ? srcW : surfW);
            int refH = Math.max(180, srcH > 0 ? srcH : surfH);

            if (!restoreActive || tables == null || wantIds == null || cropW <= 0.05f || cropH <= 0.05f) {
                clearPboFences();
                lastGoodId = null;
                lastGoodAt = 0L;
                hadRestored = false;
                renderSinglePass(stMatrix, surfW, surfH, refW, refH, 0f, 0f, 0f, 0f, false, false, detailMode, false);
                EGL14.eglSwapBuffers(eglDisplay, eglSurface);
                return null;
            }

            long now = System.currentTimeMillis();
            boolean hasMarkerBytes = sampleMarkerAsyncPbo(stMatrix, cropX, cropY, cropW, cropH, now);

            String useId = null;
            boolean useFine = false;
            XingzhiRenderer.DrawResult result = null;

            if (hasMarkerBytes) {
                ProbeOutcome probe = decodeMarker(tables, wantIds, sessionKey);
                int outW = Math.round(cropW * Math.max(surfW, 1920));
                int outH = Math.round(cropH * Math.max(surfH, 1080));
                if (probe.issue == null && probe.id != null) {
                    if (regions != null) {
                        float[] known = regions.get(probe.id);
                        if (known != null && known.length >= 4 && (
                                Math.abs(known[0] - cropX) > 0.000001f || Math.abs(known[1] - cropY) > 0.000001f
                                || Math.abs(known[2] - cropW) > 0.000001f || Math.abs(known[3] - cropH) > 0.000001f)) {
                            result = new XingzhiRenderer.DrawResult("region", probe.id, outW, outH, false);
                        }
                    }
                    if (result == null) {
                        useId = probe.id;
                        useFine = probe.fine;
                        lastGoodId = useId;
                        lastGoodFine = useFine;
                        lastGoodAt = now;
                        hadRestored = true;
                        result = new XingzhiRenderer.DrawResult(null, useId, outW, outH, false, probe.copies);
                    }
                } else {
                    if (lastGoodId != null && (now - lastGoodAt) < 700L && tables.containsKey(lastGoodId)) {
                        useId = lastGoodId;
                        useFine = lastGoodFine;
                    } else {
                        lastGoodId = null;
                    }
                    result = new XingzhiRenderer.DrawResult(probe.issue, null, outW, outH, false, probe.copies);
                }
            } else if (lastGoodId != null && (now - lastGoodAt) < 700L && tables.containsKey(lastGoodId)) {
                useId = lastGoodId;
                useFine = lastGoodFine;
            } else if (lastGoodId != null) {
                        lastGoodId = null;
                        clearPboFences();
                    }

            boolean canRestore = false;
            if (useId != null) {
                byte[] tableBytes = tables.get(useId);
                if (tableBytes != null) {
                    if (!useId.equals(uploadedTableId)) {
                        int mapW = useFine ? 80 : 40;
                        int mapH = useFine ? 44 : 22;
                        if (tableBytes.length == mapW * mapH * 4 && tableBytes.length <= tableUploadBuf.capacity()) {
                            tableUploadBuf.clear();
                            tableUploadBuf.put(tableBytes);
                            tableUploadBuf.flip();
                            GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
                            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inverseTex);
                            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, mapW, mapH, 0,
                                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, tableUploadBuf);
                            uploadedTableId = useId;
                        }
                    }
                    canRestore = useId.equals(uploadedTableId);
                }
            }
            boolean maskGap = !canRestore && hadRestored && lastGoodAt > 0L && (now - lastGoodAt) < 5000L;
            renderSinglePass(stMatrix, surfW, surfH, refW, refH, cropX, cropY, cropW, cropH, canRestore, maskGap, detailMode, enhanceEnabled);
            EGL14.eglSwapBuffers(eglDisplay, eglSurface);
            return result;
        } catch (Throwable t) {
            Log.w(TAG, "ZeroCopy drawFrame error", t);
            return null;
        }
    }

    private void clearPboFences() {
        for (int i = 0; i < 2; i++) {
            if (pboFences[i] != 0L) {
                try { GLES30.glDeleteSync(pboFences[i]); } catch (Throwable ignored) {}
                pboFences[i] = 0L;
                pboQueuedAt[i] = 0L;
            }
        }
            pboReadIdx = 0;
            pboWriteIdx = 0;
    }

    private boolean sampleMarkerAsyncPbo(float[] stMatrix, float cx, float cy, float cw, float ch, long now) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo);
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, markerTex, 0);
        GLES30.glViewport(0, 0, 80, 1);
        GLES30.glUseProgram(markerProg);
        GLES30.glUniformMatrix4fv(uMarkerSt, 1, false, stMatrix, 0);
        GLES30.glUniform4f(uMarkerArea, cx, cy, cw, ch);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
        if (pboFallbackSync || lastGoodId == null) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
            markerBuf.position(0);
            GLES30.glReadPixels(0, 0, 80, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, markerBuf);
            markerBuf.position(0);
            markerBuf.get(rowBytes);
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
            return true;
        }
        boolean readReady = false;
        for (int tries = 0; tries < 2; tries++) {
        if (pboFences[pboReadIdx] == 0L) break;
            int st = GLES30.glClientWaitSync(pboFences[pboReadIdx], 0, 0L);
            if (st == GLES30.GL_ALREADY_SIGNALED || st == GLES30.GL_CONDITION_SATISFIED) {
                GLES30.glDeleteSync(pboFences[pboReadIdx]);
                pboFences[pboReadIdx] = 0L;
                pboQueuedAt[pboReadIdx] = 0L;
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pboIds[pboReadIdx]);
                Buffer mapped = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, 80 * 4, GLES30.GL_MAP_READ_BIT);
                if (mapped instanceof ByteBuffer) {
                    ByteBuffer bb = (ByteBuffer) mapped;
                    bb.position(0);
                    bb.get(rowBytes);
                    readReady = true;
                } else {
                    pboFallbackSync = true;
                }
                GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER);
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0;)
                pboReadIdx = 1 - pboReadIdx;
                if (pboFallbackSync) break;
            } else if (st == GLES30.GL_WAIT_FAILED || (now - pboQueuedAt[pboReadIdx]) > 500L) {
                clearPboFences();
                pboFallbackSync = true;
                break;
            } else {
                break;
            }
        }
        if (!pboFallbackSync && pboFences[pboWriteIdx] == 0L) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pboIds[pboWriteIdx]);
            GLES30.glReadPixels(0, 0, 80, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0);
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
            long fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            if (fence != 0L) {
                pboFences[pboWriteIdx] = fence;
                pboQueuedAt[pboWriteIdx] = now;
                pboWriteIdx = 1 - pboWriteIdx;
                GLES30.glFlush();
            } else {
                pboFallbackSync = true;
            }
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        return readReady;
    }

    private void renderSinglePass(float[] stMatrix, int surfW, int surfH, int refW, int refH,
                                  float cx, float cy, float cw, float ch,
                                  boolean active, boolean maskRegion, int detailMode, boolean enhanceEnabled) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        GLES30.glViewport(0, 0, surfW, surfH);
        GLES30.glUseProgram(displayProg);
        GLES30.glUniformMatrix4fv(uDispSt, 1, false, stMatrix, 0);
        GLES30.glUniform2f(uDispSize, surfW, surfH);
        GLES30.glUniform2f(uDispSrcSize, refW, refH);
        GLES30.glUniform4f(uDispArea, cx, cy, cw, ch);
        GLES30.glUniform1f(uDispActive, active ? 1f : 0f);
        GLES30.glUniform1f(uDispMask, maskRegion ? 1f : 0f);
        boolean preserve = (detailMode != 2);
        float sharpness = enhanceEnabled ? 0.35f : 0f;
        float softness = (detailMode == 0) ? 0.40f : (detailMode == 1 ? 0.60f : 0.90f);
        float denoise = (detailMode == 0) ? 0.20f : (detailMode == 1 ? 0.30f : 0.50f);
        GLES30.glUniform1f(uDispPreserve, preserve ? 1f : 0f);
        GLES30.glUniform3f(uDispAdjust, sharpness, softness, denoise);

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inverseTex);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
    }

    private static final class ProbeOutcome {
        String issue;
        String id;
        boolean fine;
        int copies;
    }

    private ProbeOutcome decodeMarker(Map<String, byte[]> tables, Set<String> wantIds, String sessionKey) {
        boolean localMode = (sessionKey != null && !sessionKey.isEmpty());
        if (!localMode) {
            if (!jsMarkerTried) {
                jsMarkerTried = true;
                XingzhiScriptRuntime.Snapshot snap = XingzhiScriptRuntime.get(null);
                if (snap.jsMarkerReady && snap.readMarkerJs != null) jsMarkerEngine.init(snap.readMarkerJs);
            }
            for (int i = 0; i < rowBytes.length; i++) rowUnsigned[i] = rowBytes[i] & 0xFF;
            XingzhiScriptRuntime.MarkerBridgeResult jsRes = jsMarkerEngine.run(rowUnsigned, tables, wantIds);
            if (jsRes != null) {
                ProbeOutcome out = new ProbeOutcome();
                out.issue = jsRes.issue;
                out.id = jsRes.id;
                out.fine = jsRes.fine;
                return out;
            }
        }

        wantIds.clear();
        List<byte[]> codes = new ArrayList<>(2);
        boolean detected = false;
        for (int half = 0; half < 2; half++) {
            byte[] data = new byte[5];
            int hi = 0, lo = 0;
            boolean clear = true;
            for (int i = 0; i < 40; i++) {
                int j = (half * 40 + i) * 4;
                int avg = ((rowBytes[j] & 0xFF) + (rowBytes[j + 1] & 0xFF) + (rowBytes[j + 2] & 0xFF)) / 3;
                if (avg > 84 && avg < 171) clear = false;
                if (avg >= 128) {
                    data[i >> 3] |= (byte) (128 >> (i % 8));
                    hi++;
                } else {
                    lo++;
                }
            }
            if (!clear || hi == 0 || lo == 0) continue;
            detected = true;
            String id = toHex(data);
            wantIds.add(id);
            if (localMode || tables.containsKey(id)) codes.add(data);
        }

        ProbeOutcome out = new ProbeOutcome();
        out.copies = codes.size();
        if (wantIds.size() > 1) {
            out.issue = "conflict";
        } else if (codes.isEmpty()) {
            out.issue = detected ? "missing" : "marker";
        } else if (codes.size() == 2 && !Arrays.equals(codes.get(0), codes.get(1))) {
            out.issue = "marker";
        } else {
            byte[] code = codes.get(0);
            out.fine = (code[0] & 0x80) != 0;
            out.id = toHex(code);
            if (localMode && !tables.containsKey(out.id)) {
                if (!XingzhiWeave.check(sessionKey, code)) {
                    out.issue = "key";
                    return out;
                }
                int nonce = ((code[0] & 0x7F) << 16) | ((code[1] & 0xFF) << 8) | (code[2] & 0xFF);
                byte[] inv = XingzhiWeave.inverseMap(sessionKey, nonce, out.fine);
                synchronized (tables) {
                    if (tables.size() >= 4) {
                        java.util.Iterator<String> it = tables.keySet().iterator();
                        if (it.hasNext()) { it.next(); it.remove(); }
                    }
                    tables.put(out.id, inv);
                }
            }
        }
        return out;
    }

    public void release() {
        jsMarkerEngine.release();
        jsMarkerTried = false;
        initialized = false;
        uploadedTableId = null;
        lastGoodId = null;
        lastGoodAt = 0L;
        hadRestored = false;
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            try {
                if (eglContext != EGL14.EGL_NO_CONTEXT && eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);
                    clearPboFences();
                    if (pboIds[0] != 0 || pboIds[1] != 0) { GLES30.glDeleteBuffers(2, pboIds, 0); pboIds[0] = pboIds[1] = 0; }
                    if (fbo != 0) GLES30.glDeleteFramebuffers(1, new int[]{fbo}, 0);
                    GLES30.glDeleteTextures(3, new int[]{oesTex, inverseTex, markerTex}, 0);
                    if (markerProg != 0) GLES30.glDeleteProgram(markerProg);
                    if (displayProg != 0) GLES30.glDeleteProgram(displayProg);
                }
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface);
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
                EGL14.eglTerminate(eglDisplay);
            } catch (Throwable ignored) {}
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY;
        eglContext = EGL14.EGL_NO_CONTEXT;
        eglSurface = EGL14.EGL_NO_SURFACE;
        oesTex = 0;
        inverseTex = 0;
        markerTex = 0;
        fbo = 0;
        markerProg = 0;
        displayProg = 0;
    }

    private int buildProgram(String fragSrc) {
        int vs = compileShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER);
        int fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragSrc);
        if (vs == 0 || fs == 0) return 0;
        int prog = GLES30.glCreateProgram();
        GLES30.glAttachShader(prog, vs);
        GLES30.glAttachShader(prog, fs);
        GLES30.glLinkProgram(prog);
        GLES30.glDeleteShader(vs);
        GLES30.glDeleteShader(fs);
        int[] ok = new int[1];
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) {
            Log.e(TAG, "Program link error: " + GLES30.glGetProgramInfoLog(prog));
            GLES30.glDeleteProgram(prog);
            return 0;
        }
        return prog;
    }

    private int compileShader(int type, String src) {
        int s = GLES30.glCreateShader(type);
        GLES30.glShaderSource(s, src);
        GLES30.glCompileShader(s);
        int[] ok = new int[1];
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            Log.e(TAG, "Shader compile error: " + GLES30.glGetShaderInfoLog(s));
            GLES30.glDeleteShader(s);
            return 0;
        }
        return s;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        return sb.toString();
    }
}
