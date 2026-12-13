package io.github.spingday97.xingzhizc;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.SurfaceTexture;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;

/**
 * 零拷贝直连桥接器：
 * 拦截斗鱼目标直播间主播放器 SurfaceHolder.getSurface()，返回离屏 SurfaceTexture 代理 Surface；
 * 解码器输出帧零 CPU 拷贝直进单 Pass OES Shader，原样保持解码器原生分辨率（彻底消除竖屏缩放白条）。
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
    private static final WeakHashMap<SurfaceView, BridgeInstance> sBridges = new WeakHashMap<>();
    private static final WeakHashMap<SurfaceView, Boolean> sRejected = new WeakHashMap<>();

    private static volatile WeakReference<FrameProvider> sProviderRef;
    private static volatile long sLastFrameAt = 0L;
    private static volatile int sFps = 0;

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

    public static void install() {
        if (!sInstalled.compareAndSet(false, true)) return;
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
            Log.i(TAG, "XingzhiZeroCopyBridge installed");
        } catch (Throwable t) {
            Log.w(TAG, "Failed to install XingzhiZeroCopyBridge", t);
        }
    }

    private static void hookHolderClass(Class<?> holderCls) {
        try {
            XposedHelpers.findAndHookMethod(holderCls, "getSurface", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (Boolean.TRUE.equals(sBypass.get())) return;
                    if (!XingzhiConfig.isZeroCopyEnabled()) return;
                    if (!XingzhiHook.isInTargetRoom()) return;

                    Surface realSurface = (Surface) param.getResult();
                    if (realSurface == null || !realSurface.isValid()) return;

                    SurfaceView sv = resolveSurfaceView(param.thisObject);
                    if (sv == null || !isCandidateVideoSurfaceView(sv)) return;

                    synchronized (sBridges) {
                        if (Boolean.TRUE.equals(sRejected.get(sv))) return;
                        BridgeInstance existing = sBridges.get(sv);
                        if (existing != null) {
                            if (existing.matchesRealSurface(realSurface) && existing.isProxyValid()) {
                                param.setResult(existing.proxySurface);
                                return;
                            }
                            existing.release();
                            sBridges.remove(sv);
                        }
                    }

                    BridgeInstance created = createBridge(sv, (SurfaceHolder) param.thisObject, realSurface);
                    if (created != null && created.isProxyValid()) {
                        synchronized (sBridges) {
                            sBridges.put(sv, created);
                        }
                        param.setResult(created.proxySurface);
                    } else {
                        synchronized (sBridges) {
                            sRejected.put(sv, Boolean.TRUE);
                        }
                    }
                }
            });
            Log.i(TAG, "Hooked SurfaceHolder.getSurface on " + holderCls.getName());
        } catch (Throwable t) {
            Log.w(TAG, "Failed to hook SurfaceHolder.getSurface", t);
        }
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

    private static BridgeInstance createBridge(final SurfaceView sv, final SurfaceHolder holder, final Surface realSurface) {
        final BridgeInstance inst = new BridgeInstance(sv, realSurface);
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
        private volatile SurfaceTexture inputSt;
        private volatile Surface proxySurface;
        private volatile boolean released = false;
        private long fpsWindowStart = 0L;
        private int fpsFrameCount = 0;

        final SurfaceHolder.Callback holderCallback = new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {}

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                SurfaceView sv = svRef.get();
                if (sv != null) {
                    synchronized (sBridges) {
                        if (sBridges.get(sv) == BridgeInstance.this) {
                            sBridges.remove(sv);
                        }
                    }
                }
                release();
            }
        };

        BridgeInstance(SurfaceView sv, Surface realSurface) {
            this.svRef = new WeakReference<>(sv);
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
                    st.setOnFrameAvailableListener(surfaceTexture -> onFrame(), glHandler);
                    inputSt = st;
                    proxySurface = new Surface(st);
                    ok.set(true);
                    Log.i(TAG, "True Zero-Copy bridge started (single-pass OES + dual-PBO)");
                } catch (Throwable t) {
                    Log.w(TAG, "Zero-copy bridge start failed", t);
                } finally {
                    latch.countDown();
                }
            });
            try {
                latch.await(250, TimeUnit.MILLISECONDS);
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
