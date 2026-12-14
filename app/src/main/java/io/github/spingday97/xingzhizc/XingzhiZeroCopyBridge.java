package io.github.spingday97.xingzhizc;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCrypto;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;

/**
 * 零拷贝直连桥接器（v1.0.1 双路径接管）：
 * 路径 A：拦截 SurfaceHolder.getSurface()（取消晚到的房间号门控，0ms 即时接管）；
 * 路径 B：拦截 MediaCodec.configure / setOutputSurface / release（通吃硬解 SurfaceView 与 TextureView，自动去重防双包）；
 * 解码器输出帧零 CPU 拷贝直进单 Pass OES Shader，原样保持解码器原生分辨率。
 */
public final class XingzhiZeroCopyBridge {
    private static final String TAG = "XingzhiZC_Bridge";

    public interface FrameProvider {
        boolean isRestoreActive();
        float getCropX();
        float getCropY();
        float getCropW();
        float getCropH();
        Map<String, byte[]> getTables();
        Set<String> getWantIds();
        int getDetailMode();
        Map<String, float[]> getRegions();
        String getSessionKey();
        void onZeroCopyDrawResult(XingzhiRenderer.DrawResult result);
    }

    private static final AtomicBoolean sInstalled = new AtomicBoolean(false);
    private static final AtomicBoolean sHolderClassHooked = new AtomicBoolean(false);
    private static final ThreadLocal<Boolean> sBypass = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    private static final WeakHashMap<SurfaceView, BridgeInstance> sSvBridges = new WeakHashMap<>();
    private static final WeakHashMap<MediaCodec, BridgeInstance> sMcBridges = new WeakHashMap<>();
    private static final Set<Surface> sProxySurfaces = Collections.newSetFromMap(new WeakHashMap<>());

    private static volatile WeakReference<FrameProvider> sProviderRef;
    private static volatile long sLastFrameAt = 0L;
    private static volatile int sFps = 0;
    private static volatile String sDiagStatus = "idle";

    private XingzhiZeroCopyBridge() {}

    public static void setFrameProvider(FrameProvider provider) {
        sProviderRef = provider != null ? new WeakReference<>(provider) : null;
    }

    public static boolean isActive() {
        return XingzhiConfig.isZeroCopyEnabled()
                && sLastFrameAt > 0L
                && (System.currentTimeMillis() - sLastFrameAt) < 1500L;
    }

    public static int getFps() {
        return isActive() ? sFps : 0;
    }

    public static String getDiagStatus() {
        return isActive() ? "active" : sDiagStatus;
    }

    private static boolean isOurProxySurface(Surface s) {
        if (s == null) return false;
        synchronized (sProxySurfaces) {
            return sProxySurfaces.contains(s);
        }
    }

    private static void registerProxySurface(Surface s) {
        if (s == null) return;
        synchronized (sProxySurfaces) {
            sProxySurfaces.add(s);
        }
    }

    public static void install() {
        if (!sInstalled.compareAndSet(false, true)) return;
        installSurfaceViewHook();
    }

    private static void installSurfaceViewHook() {
        try {
            XposedHelpers.findAndHookMethod(SurfaceView.class, "getHolder", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object holder = param.getResult();
                    if (holder != null && sHolderClassHooked.compareAndSet(false, true)) {
                        hookHolderClass(holder.getClass());
                    }
                }
            });
            Log.i(TAG, "SurfaceView.getHolder hooked");
        } catch (Throwable t) {
            Log.w(TAG, "Failed to hook SurfaceView.getHolder", t);
        }
    }

    private static void hookHolderClass(Class<?> holderCls) {
        try {
            XposedHelpers.findAndHookMethod(holderCls, "getSurface", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (Boolean.TRUE.equals(sBypass.get())) return;
                    if (!XingzhiConfig.isZeroCopyEnabled()) return;

                    Surface realSurface = (Surface) param.getResult();
                    if (realSurface == null || !realSurface.isValid() || isOurProxySurface(realSurface)) return;

                    SurfaceView sv = resolveSurfaceView(param.thisObject);
                    if (sv == null || !isCandidateVideoSurfaceView(sv)) return;

                    Activity act = unwrapActivity(sv.getContext());
                    if (!XingzhiHook.isTargetOrUnknownRoom(act)) return;

                    synchronized (sSvBridges) {
                        BridgeInstance existing = sSvBridges.get(sv);
                        if (existing != null) {
                            if (existing.matchesRealSurface(realSurface) && existing.isProxyValid()) {
                                param.setResult(existing.proxySurface);
                                return;
                            }
                            existing.release();
                            sSvBridges.remove(sv);
                        }
                    }

                    BridgeInstance created = createSurfaceViewBridge(sv, (SurfaceHolder) param.thisObject, realSurface);
                    if (created != null && created.isProxyValid()) {
                        synchronized (sSvBridges) {
                            sSvBridges.put(sv, created);
                        }
                        sDiagStatus = "sv_ok";
                        param.setResult(created.proxySurface);
                    } else {
                        sDiagStatus = "sv_init_fail";
                    }
                }
            });
            Log.i(TAG, "Hooked SurfaceHolder.getSurface on " + holderCls.getName());
        } catch (Throwable t) {
            Log.w(TAG, "Failed to hook SurfaceHolder.getSurface", t);
        }
    }

    private static void installMediaCodecHook() {
        try {
            XposedHelpers.findAndHookMethod(
                    MediaCodec.class,
                    "configure",
                    MediaFormat.class,
                    Surface.class,
                    MediaCrypto.class,
                    int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!XingzhiConfig.isZeroCopyEnabled()) return;
                            if (!XingzhiHook.isInTargetRoom() && !XingzhiHook.isInPlayerActivity()) return;

                            MediaFormat fmt = (MediaFormat) param.args[0];
                            Surface realSurface = (Surface) param.args[1];
                            if (fmt == null || realSurface == null || !realSurface.isValid()) return;
                            if (isOurProxySurface(realSurface)) return;

                            String mime = fmt.getString(MediaFormat.KEY_MIME);
                            if (mime == null || !mime.startsWith("video/")) return;
                            int w = fmt.containsKey(MediaFormat.KEY_WIDTH) ? fmt.getInteger(MediaFormat.KEY_WIDTH) : 0;
                            if (w > 0 && w < 320) return;

                            MediaCodec codec = (MediaCodec) param.thisObject;
                            BridgeInstance bridge = attachMediaCodecBridge(codec, realSurface);
                            if (bridge != null && bridge.isProxyValid()) {
                                param.args[1] = bridge.proxySurface;
                                sDiagStatus = "mc_ok";
                                Log.i(TAG, "MediaCodec.configure intercepted (" + mime + " " + w + "px)");
                            } else {
                                sDiagStatus = "mc_init_fail";
                            }
                        }
                    }
            );

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                XposedHelpers.findAndHookMethod(
                        MediaCodec.class,
                        "setOutputSurface",
                        Surface.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                if (!XingzhiConfig.isZeroCopyEnabled()) return;
                                if (!XingzhiHook.isInTargetRoom() && !XingzhiHook.isInPlayerActivity()) return;

                                Surface realSurface = (Surface) param.args[0];
                                if (realSurface == null || !realSurface.isValid() || isOurProxySurface(realSurface)) return;

                                MediaCodec codec = (MediaCodec) param.thisObject;
                                BridgeInstance bridge = attachMediaCodecBridge(codec, realSurface);
                                if (bridge != null && bridge.isProxyValid()) {
                                    param.args[0] = bridge.proxySurface;
                                    sDiagStatus = "mc_swap_ok";
                                }
                            }
                        }
                );
            }

            XposedHelpers.findAndHookMethod(MediaCodec.class, "release", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    MediaCodec codec = (MediaCodec) param.thisObject;
                    BridgeInstance old;
                    synchronized (sMcBridges) {
                        old = sMcBridges.remove(codec);
                    }
                    if (old != null) old.release();
                }
            });
            Log.i(TAG, "MediaCodec hooks installed");
        } catch (Throwable t) {
            Log.w(TAG, "Failed to install MediaCodec hooks", t);
        }
    }

    private static BridgeInstance attachMediaCodecBridge(MediaCodec codec, Surface realSurface) {
        synchronized (sMcBridges) {
            BridgeInstance existing = sMcBridges.get(codec);
            if (existing != null) {
                if (existing.matchesRealSurface(realSurface) && existing.isProxyValid()) {
                    return existing;
                }
                existing.release();
                sMcBridges.remove(codec);
            }
        }
        BridgeInstance created = new BridgeInstance(null, realSurface, 1920, 1080);
        if (!created.start()) {
            created.release();
            return null;
        }
        synchronized (sMcBridges) {
            sMcBridges.put(codec, created);
        }
        return created;
    }

    private static SurfaceView resolveSurfaceView(Object holder) {
        try {
            Object outer = XposedHelpers.getObjectField(holder, "this$0");
            return (outer instanceof SurfaceView) ? (SurfaceView) outer : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isCandidateVideoSurfaceView(SurfaceView sv) {
        String cls = sv.getClass().getName().toLowerCase();
        if (cls.contains("danmu") || cls.contains("svga") || cls.contains("pag") || cls.contains("gift")) {
            return false;
        }
        Activity act = unwrapActivity(sv.getContext());
        if (act == null) return false;
        String actName = act.getClass().getName();
        if (!actName.contains("RamboPlayerActivity") && !actName.contains("PlayerActivity")) {
            return false;
        }
        int w = sv.getWidth();
        return w == 0 || w >= 240;
    }

    private static Activity unwrapActivity(Context ctx) {
        Context cur = ctx;
        int depth = 0;
        while (cur instanceof ContextWrapper && depth++ < 8) {
            if (cur instanceof Activity) return (Activity) cur;
            cur = ((ContextWrapper) cur).getBaseContext();
        }
        return (cur instanceof Activity) ? (Activity) cur : null;
    }

    private static int[] computeBufferSize(int rawW, int rawH) {
        int w = rawW >= 320 ? rawW : 1920;
        int h = rawH >= 180 ? rawH : 1080;
        if (h > 1080) {
            w = Math.max(320, Math.round(w * 1080f / h));
            h = 1080;
        }
        if (w > 2560) {
            h = Math.max(180, Math.round(h * 2560f / w));
            w = 2560;
        }
        w = (w + 1) & ~1;
        h = (h + 1) & ~1;
        return new int[]{w, h};
    }

    private static BridgeInstance createSurfaceViewBridge(final SurfaceView sv, final SurfaceHolder holder, final Surface realSurface) {
        int[] dims = computeBufferSize(sv.getWidth(), sv.getHeight());
        final BridgeInstance inst = new BridgeInstance(sv, realSurface, dims[0], dims[1]);
        if (!inst.start()) {
            inst.release();
            return null;
        }
        try {
            sBypass.set(Boolean.TRUE);
            holder.addCallback(inst.holderCallback);
        } catch (Throwable ignored) {
        } finally {
            sBypass.set(Boolean.FALSE);
        }
        return inst;
    }

    private static final class BridgeInstance {
        private final WeakReference<SurfaceView> svRef;
        private final WeakReference<Surface> realSurfaceRef;
        private final HandlerThread glThread;
        private final Handler glHandler;
        private final XingzhiZeroCopyRenderer renderer = new XingzhiZeroCopyRenderer();
        private final float[] stMatrix = new float[16];
        private volatile int bufW;
        private volatile int bufH;
        private volatile SurfaceTexture inputSt;
        private volatile Surface proxySurface;
        private volatile boolean released = false;
        private long fpsWindowStart = 0L;
        private int fpsFrameCount = 0;

        final SurfaceHolder.Callback holderCallback = new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {}

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                if (released || width < 320 || height < 180) return;
                final int[] dims = computeBufferSize(width, height);
                if (dims[0] == bufW && dims[1] == bufH) return;
                bufW = dims[0];
                bufH = dims[1];
                glHandler.post(() -> {
                    SurfaceTexture st = inputSt;
                    if (!released && st != null) {
                        try { st.setDefaultBufferSize(dims[0], dims[1]); } catch (Throwable ignored) {}
                    }
                });
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                SurfaceView sv = svRef != null ? svRef.get() : null;
                if (sv != null) {
                    synchronized (sSvBridges) {
                        if (sSvBridges.get(sv) == BridgeInstance.this) {
                            sSvBridges.remove(sv);
                        }
                    }
                }
                release();
            }
        };

        BridgeInstance(SurfaceView sv, Surface realSurface, int initW, int initH) {
            this.bufW = initW;
            this.bufH = initH;
            this.svRef = sv != null ? new WeakReference<>(sv) : null;
            this.realSurfaceRef = new WeakReference<>(realSurface);
            this.glThread = new HandlerThread("XingzhiZeroCopyGL");
            this.glThread.start();
            this.glHandler = new Handler(glThread.getLooper());
        }

        boolean matchesRealSurface(Surface s) {
            return s != null && s == realSurfaceRef.get();
        }

        boolean isProxyValid() {
            return !released && proxySurface != null && proxySurface.isValid();
        }

        boolean start() {
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicBoolean ok = new AtomicBoolean(false);
            glHandler.post(() -> {
                try {
                    Surface rs = realSurfaceRef.get();
                    if (rs == null || !rs.isValid()) return;
                    if (!renderer.init(rs)) return;
                    int oesId = renderer.getOesTexId();
                    if (oesId == 0) return;

                    SurfaceTexture st = new SurfaceTexture(oesId);
                    st.setDefaultBufferSize(bufW, bufH);
                    st.setOnFrameAvailableListener(surfaceTexture -> onFrame(), glHandler);
                    Surface ps = new Surface(st);
                    registerProxySurface(ps);
                    inputSt = st;
                    proxySurface = ps;
                    ok.set(true);
                    Log.i(TAG, "True Zero-Copy bridge started (single-pass OES + dual-PBO)");
                } catch (Throwable t) {
                    Log.w(TAG, "Zero-copy bridge start failed", t);
                } finally {
                    latch.countDown();
                }
            });
            try {
                latch.await(1500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {}
            return ok.get();
        }

        private void onFrame() {
            if (released || inputSt == null) return;
            try {
                inputSt.updateTexImage();
                inputSt.getTransformMatrix(stMatrix);
                long now = System.currentTimeMillis();
                sLastFrameAt = now;

                if (fpsWindowStart == 0L) fpsWindowStart = now;
                fpsFrameCount++;
                long elapsed = now - fpsWindowStart;
                if (elapsed >= 1000L) {
                    sFps = Math.round(fpsFrameCount * 1000f / elapsed);
                    fpsWindowStart = now;
                    fpsFrameCount = 0;
                }

                FrameProvider provider = sProviderRef != null ? sProviderRef.get() : null;
                boolean restoreActive = provider != null && provider.isRestoreActive();
                XingzhiRenderer.DrawResult res = renderer.drawFrame(
                        stMatrix,
                        bufW, bufH,
                        restoreActive,
                        restoreActive ? provider.getCropX() : 0f,
                        restoreActive ? provider.getCropY() : 0f,
                        restoreActive ? provider.getCropW() : 0f,
                        restoreActive ? provider.getCropH() : 0f,
                        restoreActive ? provider.getTables() : null,
                        restoreActive ? provider.getWantIds() : null,
                        restoreActive ? provider.getDetailMode() : 1,
                        restoreActive ? provider.getRegions() : null,
                        restoreActive ? provider.getSessionKey() : null
                );
                if (restoreActive && res != null) {
                    provider.onZeroCopyDrawResult(res);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Zero-copy onFrame error", t);
            }
        }

        void release() {
            if (released) return;
            released = true;
            glHandler.post(() -> {
                try {
                    if (inputSt != null) inputSt.setOnFrameAvailableListener(null);
                    if (proxySurface != null) {
                        proxySurface.release();
                        proxySurface = null;
                    }
                    if (inputSt != null) {
                        inputSt.release();
                        inputSt = null;
                    }
                    renderer.release();
                } catch (Throwable ignored) {
                } finally {
                    glThread.quitSafely();
                }
            });
        }
    }
}
