package io.github.spingday97.xingzhizc;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 星织 · 斗鱼 11921577 直播间客户端原生画面还原 Hook
 */
public class XingzhiHook {
    private static final String TAG = "XingzhiZC";
    private static final String TARGET_RID = "11921577";
    private static final String OVERLAY_TAG = "xingzhi_overlay";
    private static final String COVER_TAG = "xingzhi_cover";
    private static final String PANEL_TAG = "xingzhi_panel";
    private static final String[] ENDPOINTS = {
            "https://139.224.198.64/xingzhi/v2/"
    };

    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static final ExecutorService sNetPool = Executors.newSingleThreadExecutor();
    private static final ExecutorService sGatePool = Executors.newCachedThreadPool();
    private static volatile ClassLoader sClassLoader;

    private static Session sSession;
    private static volatile boolean sInTargetRoom = false;
    private static volatile boolean sInPlayerActivity = false;
    public static boolean isInTargetRoom() { return sInTargetRoom; }
    public static boolean isInPlayerActivity() { return sInPlayerActivity; }
    public static boolean isTargetOrUnknownRoom(Activity act) {
        if (sInTargetRoom) return true;
        if (act == null) return sInPlayerActivity;
        String rid = resolveGlobalRoomId(act);
        if (TextUtils.isEmpty(rid)) return isPlayerActivity(act);
        if (TARGET_RID.equals(rid)) {
            sInTargetRoom = true;
            return true;
        }
        return false;
    }
    private static volatile long sPreferOriginUntil = 0L;
    private static volatile long sFailoverUntil = 0L;

    public static boolean isInXingzhiRoom() {
        return sInTargetRoom;
    }

    public static void hook(final XC_LoadPackage.LoadPackageParam lpparam) {
        sClassLoader = lpparam.classLoader;

        try {
            Class<?> neuronCls = XposedHelpers.findClassIfExists(
                    "com.douyu.module.player.p.rambodefinition.RamboDefinitionNeuron",
                    lpparam.classLoader);
            Class<?> rtmpInfoCls = XposedHelpers.findClassIfExists(
                    "com.douyu.sdk.playerframework.business.live.liveuser.beans.RoomRtmpInfo",
                    lpparam.classLoader);
            if (neuronCls != null && rtmpInfoCls != null) {
                XposedHelpers.findAndHookMethod(neuronCls, "lC", rtmpInfoCls, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                                                try {
                            Object rtmpInfo = param.args[0];
                            String rid = rtmpInfo != null ? (String) XposedHelpers.getObjectField(rtmpInfo, "roomId") : null;
                            Object actObj = XposedHelpers.callMethod(param.thisObject, "lE");
                            if (actObj instanceof Activity) {
                                final Activity act = (Activity) actObj;
                                final String finalRid = rid;
                                sMain.post(() -> onRoomSignal(act, finalRid));
                            }
                        } catch (Throwable ignored) {}
                    }
                });
            }
        } catch (Throwable t) {
            Log.w(TAG, "Hook RamboDefinitionNeuron.lC failed", t);
        }

        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onCreate", Bundle.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Activity act = (Activity) param.thisObject;
                    if (!isPlayerActivity(act)) return;
                    sInPlayerActivity = true;
                    String rid = resolveGlobalRoomId(act);
                    if (TARGET_RID.equals(rid)) {
                        sInTargetRoom = true;
                    }
                }
            });

            XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Activity act = (Activity) param.thisObject;
                    if (!isPlayerActivity(act)) return;
                    sInPlayerActivity = true;
                    if (sSession != null && sSession.isFor(act)) {
                        sSession.resumeCapture();
                    }
                    sMain.postDelayed(() -> {
                        if (!act.isFinishing() && !act.isDestroyed()) {
                            onRoomSignal(act, resolveGlobalRoomId(act));
                        }
                    }, 600);
                }
            });

            XposedHelpers.findAndHookMethod(Activity.class, "onPause", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Activity act = (Activity) param.thisObject;
                    if (sSession != null && sSession.isFor(act)) {
                        sSession.pauseCapture();
                    }
                }
            });

            XposedHelpers.findAndHookMethod(Activity.class, "onConfigurationChanged", Configuration.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Activity act = (Activity) param.thisObject;
                    if (sSession != null && sSession.isFor(act)) {
                        sMain.post(() -> sSession.onOrientationChanged());
                        sMain.postDelayed(() -> {
                            if (sSession != null && sSession.isFor(act)) sSession.onOrientationChanged();
                        }, 180);
                        sMain.postDelayed(() -> {
                            if (sSession != null && sSession.isFor(act)) sSession.onOrientationChanged();
                        }, 500);
                        sMain.postDelayed(() -> {
                            if (sSession != null && sSession.isFor(act)) sSession.onOrientationChanged();
                        }, 900);
                    }
                }
            });

            XposedHelpers.findAndHookMethod(Activity.class, "onDestroy", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Activity act = (Activity) param.thisObject;
                    if (isPlayerActivity(act)) {
                        sInPlayerActivity = false;
                    }
                    if (sSession != null && sSession.isFor(act)) {
                        sSession.detach();
                        sSession = null;
                    }
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "Hook Activity lifecycle failed", t);
        }

        Log.i(TAG, "XingzhiHook installed for room " + TARGET_RID);
    }

    private static boolean isPlayerActivity(Activity act) {
        if (act == null) return false;
        String name = act.getClass().getName();
        return name.contains("RamboPlayerActivity") || name.contains("PlayerActivity");
    }

    private static String resolveGlobalRoomId(Activity act) {
        try {
            if (sClassLoader != null) {
                Class<?> mgrCls = XposedHelpers.findClassIfExists(
                        "com.douyu.sdk.playerframework.business.manager.RoomInfoManager", sClassLoader);
                if (mgrCls != null) {
                    Object mgr = XposedHelpers.callStaticMethod(mgrCls, "k");
                    if (mgr != null) {
                        Object rid = XposedHelpers.callMethod(mgr, "r");
                        if (rid != null && !TextUtils.isEmpty(rid.toString())) {
                            return rid.toString();
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            if (act != null && act.getIntent() != null && act.getIntent().getExtras() != null) {
                for (String key : new String[]{"room_id", "roomId", "rid"}) {
                    Object v = act.getIntent().getExtras().get(key);
                    if (v != null && !TextUtils.isEmpty(v.toString())) return v.toString();
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void onRoomSignal(Activity act, String rid) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        if (TextUtils.isEmpty(rid)) {
            rid = resolveGlobalRoomId(act);
        }
        if (TARGET_RID.equals(rid)) {
            sInTargetRoom = true;
            if (sSession != null && sSession.isFor(act)) {
                sSession.resumeCapture();
                return;
            }
            if (sSession != null) {
                sSession.detach();
                sSession = null;
            }
            sSession = new Session(act);
            sSession.attachPanel();
        } else {
            sInTargetRoom = false;
            if (sSession != null && sSession.isFor(act)) {
                sSession.detach();
                sSession = null;
            }
        }
    }

    private static final class AuthState {
        final String sid;
        final String uidHash;
        final String secret;
        final long start;

        AuthState(String sid, String uidHash, String secret, long start) {
            this.sid = sid;
            this.uidHash = uidHash;
            this.secret = secret;
            this.start = start;
        }
    }

    private static final class Session implements XingzhiZeroCopyBridge.FrameProvider {
        private final WeakReference<Activity> actRef;
        private LinearLayout panelRoot;
        private LinearLayout bodyLayout;
        private TextView titleTv;
        private TextView toggleTv;
        private EditText uidInput;
        private Button startBtn;
        private Button copyBtn;
        private Button refreshPosBtn;
        private Button lockBtn;
        private Button sharpnessBtn;
        private Button captureResBtn;
        private Button enhanceBtn;
        private Button zeroCopyBtn;
        private long pcFpsWindowStart = 0L;
        private int pcFpsCount = 0;
        private volatile int pcFps = 0;
        private TextView stateTv;
        private TextView diagTv;
        private volatile int detailMode = 1; // 0=字幕极清, 1=清晰优先(2.3默认), 2=接缝柔和

        private TextureView overlayView;
        private TextView coverView;
        private View trackedVideoView;
        private View.OnLayoutChangeListener videoLayoutListener;

        private HandlerThread glThread;
        private Handler glHandler;
        private HandlerThread copyThread;
        private Handler copyHandler;
        private final XingzhiRenderer renderer = new XingzhiRenderer();
        private final Bitmap[] capturePool = new Bitmap[2];
        private final int[] vLoc = new int[2];
        private final int[] pLoc = new int[2];

        private volatile AuthState auth;
        private volatile String cmd = "";
        private volatile int rev = 0;
        private volatile long nextPollAt = 0;
        private volatile boolean polling = false;
        private volatile long goodUntil = 0;
        private volatile long lastOkAt = 0;
        private volatile boolean active = false;
        private volatile boolean collapsed = false;
        private volatile boolean detached = false;
        private volatile boolean paused = false;
        private final Object slotLock = new Object();
        private volatile boolean copyInFlight = false;
        private volatile int glBusySlot = -1;
        private volatile boolean vsyncScheduled = false;
        private long lastPosCheckAt = 0L;
        private volatile boolean uiRestoredVisible = false;
        private volatile String lastUiTitle = "";

        private volatile float cropX = 0f, cropY = 0f, cropW = 0f, cropH = 0f;
        private volatile boolean hasCrop = false;
        private volatile boolean use169Fit = false;
        private volatile float[] headCrop = null;
        private volatile String currentId = "";
        private volatile boolean verified = false;
        private volatile long waitingSince = 0L;
        private volatile int failures = 0;
        private volatile int attempts = 0;
        private volatile long retryAt = 0L;
        private volatile int fastRetry = 0;
        private volatile String missingKey = "";
        private volatile long missingUntil = 0L;
        private volatile long gapSince = 0L;
        private volatile String lastReason = "";
        private volatile boolean gapMasked = false;
        private volatile long currentSince = 0L;
        private volatile long period = 2000L;
        private volatile long roundTrip = 300L;
        private volatile long jitter = 0L;
        private volatile String lastSize = "";
        private volatile String sessionKey = "";
        private volatile boolean localMatched = false;
        private volatile long mismatchSince = 0L;
        private volatile long mismatchLast = 0L;
        private volatile int mismatchFrames = 0;
        private volatile int mismatchDuplicates = 0;

        private final Set<String> wantIds = Collections.newSetFromMap(new ConcurrentHashMap<>());
        private final Map<String, float[]> regions = new ConcurrentHashMap<>();
        private final Map<String, List<String>> following = new ConcurrentHashMap<>();
        private final Map<String, byte[]> tables = Collections.synchronizedMap(
                new LinkedHashMap<String, byte[]>(20, 0.75f, false) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
                        if (size() > 12) {
                            regions.remove(eldest.getKey());
                            following.remove(eldest.getKey());
                            return true;
                        }
                        return false;
                    }
                });

        private final Runnable pollTicker = new Runnable() {
            @Override
            public void run() {
                if (detached) return;
                if (goodUntil > 0 && System.currentTimeMillis() >= goodUntil) {
                    pauseRestore("验证连接暂时中断，正在自动恢复。");
                }
                updatePanelAppearance();
                if (!paused) {
                    if (TextUtils.isEmpty(sessionKey)) {
                        maybePoll(false);
                    }
                    if (hasCrop && System.currentTimeMillis() < goodUntil) {
                        ensureVideoAttached();
                    }
                }
                sMain.postDelayed(this, 300);
            }
        };

        private final Choreographer.FrameCallback vsyncCallback = new Choreographer.FrameCallback() {
            @Override
            public void doFrame(long frameTimeNanos) {
                vsyncScheduled = false;
                if (detached || paused) return;
                long now = System.currentTimeMillis();
                if (auth != null && hasCrop && now < goodUntil
                        && trackedVideoView != null && overlayView != null) {
                    if (now - lastPosCheckAt >= 500L) {
                        lastPosCheckAt = now;
                        positionOverlay();
                    }
                    if (renderer.isInitialized()) captureAndDraw();
                }
                scheduleNextFrame();
            }
        };

        private final Runnable frameTicker = new Runnable() {
            @Override
            public void run() { scheduleNextFrame(); }
        };

        private void scheduleNextFrame() {
            if (detached || paused || vsyncScheduled) return;
            vsyncScheduled = true;
            Choreographer.getInstance().postFrameCallback(vsyncCallback);
        }

        private void stopFrameLoop() {
            vsyncScheduled = false;
            sMain.removeCallbacks(frameTicker);
            try { Choreographer.getInstance().removeFrameCallback(vsyncCallback); } catch (Throwable ignored) {}
        }

        Session(Activity act) {
            this.actRef = new WeakReference<>(act);
            glThread = new HandlerThread("XingzhiGL");
            glThread.start();
            glHandler = new Handler(glThread.getLooper());
            copyThread = new HandlerThread("XingzhiCopy");
            copyThread.start();
            copyHandler = new Handler(copyThread.getLooper());
            XingzhiZeroCopyBridge.setFrameProvider(this);
        }

        boolean isFor(Activity act) {
            return act != null && act == actRef.get();
        }

        void onOrientationChanged() {
            if (detached) return;
            if (panelRoot != null) {
                panelRoot.setTranslationX(0f);
                panelRoot.setTranslationY(0f);
                panelRoot.bringToFront();
            }
            updatePanelAppearance();
            if (hasCrop && System.currentTimeMillis() < goodUntil) {
                ensureVideoAttached();
            }
        }

        void pauseCapture() {
            paused = true;
            uiRestoredVisible = false;
            lastUiTitle = "";
            lastPosCheckAt = 0L;
            stopFrameLoop();
            if (overlayView != null) overlayView.setAlpha(0f);
            if (coverView != null) coverView.setVisibility(View.GONE);
        }

        void resumeCapture() {
            if (detached) return;
            paused = false;
            synchronized (slotLock) {
                copyInFlight = false;
                glBusySlot = -1;
            }
            if (coverView != null) coverView.setVisibility(View.VISIBLE);
            nextPollAt = 0;
            lastPosCheckAt = 0L;
            stopFrameLoop();
            sMain.postDelayed(frameTicker, 80);
            if (overlayView != null && overlayView.isAvailable() && !renderer.isInitialized()) {
                final SurfaceTexture st = overlayView.getSurfaceTexture();
                if (st != null) {
                    glHandler.post(() -> renderer.init(st));
                }
            }
            if (auth != null && TextUtils.isEmpty(sessionKey)) {
                maybePoll(false);
            }
        }

        void attachPanel() {
            Activity act = actRef.get();
            if (act == null || detached) return;
            ViewGroup content = act.findViewById(android.R.id.content);
            if (content == null) return;
            View existing = content.findViewWithTag(PANEL_TAG);
            if (existing != null) content.removeView(existing);

            panelRoot = buildFloatingPanel(act);
            panelRoot.setTag(PANEL_TAG);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    dp(act, 220), ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.TOP | Gravity.END;
            lp.topMargin = dp(act, 84);
            lp.rightMargin = dp(act, 12);
            content.addView(panelRoot, lp);

            sMain.postDelayed(pollTicker, 300);
            sMain.postDelayed(frameTicker, 100);
        }

        private LinearLayout buildFloatingPanel(final Activity act) {
            LinearLayout card = new LinearLayout(act);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.parseColor("#F5FCFFFD"));
            bg.setCornerRadius(dp(act, 12));
            bg.setStroke(dp(act, 1), Color.parseColor("#C6DCD5"));
            card.setBackground(bg);
            card.setElevation(dp(act, 8));

            LinearLayout header = new LinearLayout(act);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);

            TextView badge = new TextView(act);
            badge.setText("星织");
            badge.setTextColor(Color.WHITE);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setPadding(dp(act, 6), dp(act, 2), dp(act, 6), dp(act, 2));
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setColor(Color.parseColor("#117154"));
            badgeBg.setCornerRadius(dp(act, 6));
            badge.setBackground(badgeBg);
            header.addView(badge);

            titleTv = new TextView(act);
            titleTv.setText("视频解锁");
            titleTv.setTextColor(Color.parseColor("#16372F"));
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            titleTv.setTypeface(Typeface.DEFAULT_BOLD);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            tlp.leftMargin = dp(act, 6);
            header.addView(titleTv, tlp);

            toggleTv = new TextView(act);
            toggleTv.setText("收起");
            toggleTv.setTextColor(Color.parseColor("#256256"));
            toggleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            toggleTv.setPadding(dp(act, 7), dp(act, 3), dp(act, 7), dp(act, 3));
            GradientDrawable tbg = new GradientDrawable();
            tbg.setColor(Color.parseColor("#ECF5F1"));
            tbg.setCornerRadius(dp(act, 6));
            toggleTv.setBackground(tbg);
            toggleTv.setOnClickListener(v -> setCollapsed(!collapsed));
            header.addView(toggleTv);

            header.setOnTouchListener(new View.OnTouchListener() {
                float downX, downY, origTx, origTy;
                @Override
                public boolean onTouch(View v, MotionEvent e) {
                    switch (e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            downX = e.getRawX();
                            downY = e.getRawY();
                            origTx = card.getTranslationX();
                            origTy = card.getTranslationY();
                            return true;
                        case MotionEvent.ACTION_MOVE:
                            card.setTranslationX(origTx + (e.getRawX() - downX));
                            card.setTranslationY(origTy + (e.getRawY() - downY));
                            return true;
                        default:
                            return false;
                    }
                }
            });
            card.addView(header);

            bodyLayout = new LinearLayout(act);
            bodyLayout.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.topMargin = dp(act, 8);

            uidInput = new EditText(act);
            uidInput.setHint("输入本人斗鱼数字 UID");
            uidInput.setText(XingzhiConfig.getUid(act));
            uidInput.setInputType(InputType.TYPE_CLASS_NUMBER);
            uidInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(19)});
            uidInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            uidInput.setTextColor(Color.parseColor("#18352F"));
            uidInput.setHintTextColor(Color.parseColor("#8CA69E"));
            uidInput.setSingleLine(true);
            uidInput.setPadding(dp(act, 8), dp(act, 6), dp(act, 8), dp(act, 6));
            GradientDrawable inputBg = new GradientDrawable();
            inputBg.setColor(Color.WHITE);
            inputBg.setCornerRadius(dp(act, 7));
            inputBg.setStroke(dp(act, 1), Color.parseColor("#C3D5CF"));
            uidInput.setBackground(inputBg);
            bodyLayout.addView(uidInput);

            startBtn = makeBtn(act, "生成本页指令", "#09654F", Color.WHITE);
            startBtn.setOnClickListener(v -> onStartClick());
            bodyLayout.addView(startBtn, btnLp(act));

            copyBtn = makeBtn(act, "", "#E1F3EC", Color.parseColor("#12553E"));
            copyBtn.setVisibility(View.GONE);
            copyBtn.setOnClickListener(v -> copyCommand(act));
            bodyLayout.addView(copyBtn, btnLp(act));

            LinearLayout actionRow = makeRow(act);
            refreshPosBtn = makeChipBtn(act, "更新位置", "#E6F1ED", Color.parseColor("#1D5C4C"));
            refreshPosBtn.setVisibility(View.GONE);
            refreshPosBtn.setOnClickListener(v -> maybePoll(true));
            actionRow.addView(refreshPosBtn, chipLp(act, 0));

            lockBtn = makeChipBtn(act, "关闭还原", "#EDF4F1", Color.parseColor("#216351"));
            lockBtn.setVisibility(View.GONE);
            lockBtn.setOnClickListener(v -> reset("本页已停止还原。"));
            actionRow.addView(lockBtn, chipLp(act, 5));
            bodyLayout.addView(actionRow, rowLp(act));

            LinearLayout gridRow1 = makeRow(act);
            sharpnessBtn = makeChipBtn(act, "清晰优先", "#F2F7F5", Color.parseColor("#154737"));
            sharpnessBtn.setOnClickListener(v -> {
                detailMode = (detailMode + 1) % 3;
                String label = (detailMode == 0) ? "字幕极清" : (detailMode == 1 ? "清晰优先" : "接缝柔和");
                sharpnessBtn.setText(label);
            });
            gridRow1.addView(sharpnessBtn, chipLp(act, 0));

            boolean cap2kInit = XingzhiConfig.isCapture2kEnabled();
            captureResBtn = makeChipBtn(act, cap2kInit ? "分辨率：2K" : "分辨率：1080p", "#F2F7F5", Color.parseColor("#154737"));
            captureResBtn.setOnClickListener(v -> {
                boolean next = !XingzhiConfig.isCapture2kEnabled();
                XingzhiConfig.setCapture2kEnabled(act, next);
                captureResBtn.setText(next ? "分辨率：2K" : "分辨率：1080p");
            });
            gridRow1.addView(captureResBtn, chipLp(act, 5));
            bodyLayout.addView(gridRow1, rowLp(act));

            boolean zcInit = XingzhiConfig.isZeroCopyEnabled();
            zeroCopyBtn = makeChipBtn(act, zcInit ? "零拷贝：开（重进生效）" : "零拷贝：关（PixelCopy）", "#E1F3EC", Color.parseColor("#09654F"));
            zeroCopyBtn.setOnClickListener(v -> {
                boolean next = !XingzhiConfig.isZeroCopyEnabled();
                XingzhiConfig.setZeroCopyEnabled(act, next);
                zeroCopyBtn.setText(next ? "零拷贝：开（重进生效）" : "零拷贝：关（PixelCopy）");
                Toast.makeText(act, next ? "已开启零拷贝，重新进入直播间生效" : "已切换回 PixelCopy", Toast.LENGTH_SHORT).show();
            });
            bodyLayout.addView(zeroCopyBtn, btnLp(act));

            boolean enhInit = XingzhiConfig.isEnhanceEnabled();
            enhanceBtn = makeChipBtn(act, enhInit ? "画质增强：开" : "画质增强：关", "#F2F7F5", Color.parseColor("#154737"));
            enhanceBtn.setOnClickListener(v -> {
                boolean next = !XingzhiConfig.isEnhanceEnabled();
                XingzhiConfig.setEnhanceEnabled(act, next);
                enhanceBtn.setText(next ? "画质增强：开" : "画质增强：关");
            });
            bodyLayout.addView(enhanceBtn, btnLp(act));

            stateTv = new TextView(act);
            stateTv.setText("仅对 11921577 直播间生效。");
            stateTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            stateTv.setTextColor(Color.parseColor("#785725"));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(act, 6);
            bodyLayout.addView(stateTv, slp);

            diagTv = new TextView(act);
            diagTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            diagTv.setTextColor(Color.parseColor("#48645D"));
            diagTv.setVisibility(View.GONE);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dlp.topMargin = dp(act, 3);
            bodyLayout.addView(diagTv, dlp);



            card.addView(bodyLayout, blp);
            return card;
        }

        private Button makeBtn(Context ctx, String text, String bgHex, int fgColor) {
            Button b = new Button(ctx);
            b.setText(text);
            b.setAllCaps(false);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            b.setTextColor(fgColor);
            b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setMinHeight(0);
            b.setMinimumHeight(0);
            b.setPadding(dp(ctx, 8), dp(ctx, 7), dp(ctx, 8), dp(ctx, 7));
            GradientDrawable d = new GradientDrawable();
            d.setColor(Color.parseColor(bgHex));
            d.setCornerRadius(dp(ctx, 7));
            b.setBackground(d);
            return b;
        }

        private LinearLayout.LayoutParams btnLp(Context ctx) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(ctx, 5);
            return lp;
        }

        private LinearLayout makeRow(Context ctx) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            return row;
        }

        private LinearLayout.LayoutParams rowLp(Context ctx) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(ctx, 5);
            return lp;
        }

        private Button makeChipBtn(Context ctx, String text, String bgHex, int fgColor) {
            Button b = new Button(ctx);
            b.setText(text);
            b.setAllCaps(false);
            b.setSingleLine(true);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            b.setTextColor(fgColor);
            b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setMinHeight(0);
            b.setMinimumHeight(0);
            b.setPadding(dp(ctx, 4), dp(ctx, 5), dp(ctx, 4), dp(ctx, 5));
            GradientDrawable d = new GradientDrawable();
            d.setColor(Color.parseColor(bgHex));
            d.setCornerRadius(dp(ctx, 6));
            b.setBackground(d);
            return b;
        }

        private LinearLayout.LayoutParams chipLp(Context ctx, int leftDp) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (leftDp > 0) lp.leftMargin = dp(ctx, leftDp);
            return lp;
        }

        private void setCollapsed(boolean value) {
            collapsed = value;
            Activity act = actRef.get();
            if (bodyLayout != null) {
                bodyLayout.setVisibility(value ? View.GONE : View.VISIBLE);
            }
            if (toggleTv != null) {
                toggleTv.setText(value ? "展开" : "收起");
            }
            if (panelRoot != null && act != null) {
                ViewGroup.LayoutParams lp = panelRoot.getLayoutParams();
                if (lp != null) {
                    lp.width = value ? ViewGroup.LayoutParams.WRAP_CONTENT : dp(act, 220);
                    panelRoot.setLayoutParams(lp);
                }
            }
            updatePanelAppearance();
        }

        private void updatePanelAppearance() {
            if (detached || panelRoot == null) return;
            Activity act = actRef.get();
            boolean inPip = act != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && act.isInPictureInPictureMode();
            int wantVis = inPip ? View.GONE : View.VISIBLE;
            if (panelRoot.getVisibility() != wantVis) {
                panelRoot.setVisibility(wantVis);
            }
            float wantAlpha = (collapsed && active) ? 0.32f : 1.0f;
            if (Math.abs(panelRoot.getAlpha() - wantAlpha) > 0.01f) {
                panelRoot.setAlpha(wantAlpha);
            }
            if (act != null && panelRoot.getLayoutParams() instanceof FrameLayout.LayoutParams) {
                boolean isLand = act.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
                int wantTop = dp(act, isLand ? 16 : 84);
                FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) panelRoot.getLayoutParams();
                if (flp.topMargin != wantTop) {
                    flp.topMargin = wantTop;
                    panelRoot.setLayoutParams(flp);
                }
            }
        }

        private float[] effectiveCrop(int vw, int vh) {
            float fx = 0f, fy = 0f, fw = 1f, fh = 1f;
            if (use169Fit && vw > 0 && vh > 0) {
                float ratio = (float) vw / vh;
                float target = 16f / 9f;
                if (ratio > target + 0.03f) {
                    fw = target / ratio;
                    fx = (1f - fw) * 0.5f;
                } else if (ratio < target - 0.03f) {
                    fh = ratio / target;
                    fy = (1f - fh) * 0.5f;
                }
            }
            return new float[]{fx + cropX * fw, fy + cropY * fh, cropW * fw, cropH * fh};
        }

        private void say(final String msg, final boolean ok) {
            sMain.post(() -> {
                if (detached || stateTv == null) return;
                if (!msg.equals(stateTv.getText().toString())) {
                    stateTv.setText(msg);
                }
                stateTv.setTextColor(Color.parseColor(ok ? "#097755" : "#785725"));
            });
        }

        private void setTitle(final String t) {
            sMain.post(() -> {
                if (!detached && titleTv != null) titleTv.setText(t);
            });
        }

        private void copyCommand(Activity act) {
            if (TextUtils.isEmpty(cmd)) return;
            try {
                ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("xingzhi_cmd", cmd));
                    say("已复制，请粘贴到弹幕框并发送。", false);
                    Toast.makeText(act, "已复制：" + cmd, Toast.LENGTH_SHORT).show();
                }
            } catch (Throwable t) {
                say("请手动输入 " + cmd, false);
            }
        }

        private void onStartClick() {
            Activity act = actRef.get();
            if (act == null || uidInput == null) return;
            final String uid = uidInput.getText().toString().trim();
            if (!uid.matches("^[1-9]\\d{0,18}$")) {
                say("请填写自己的数字 UID。", false);
                return;
            }
            XingzhiConfig.setUid(act, uid);
            final int n = ++rev;
            startBtn.setEnabled(false);
            say("正在确认主播推流…", false);

            sNetPool.execute(() -> {
                JSONObject res = requestGateway("status", "{\"rid\":\"" + TARGET_RID + "\"}");
                if (n != rev || detached) return;
                String state = res.optString("state", "network");
                if (!"online".equals(state)) {
                    final String msg = "offline".equals(state)
                            ? "主播暂未开启星织，请稍后再试。"
                            : diagnose(res.optString("code", "DATA"));
                    sMain.post(() -> reset(msg));
                    return;
                }
                try {
                    String sid = res.getString("sid");
                    long start = res.getLong("now");
                    byte[] rand = new byte[32];
                    new SecureRandom().nextBytes(rand);
                    String secret = hex(rand);
                    String uidHash = sha256(sid + "." + uid);
                    String code = sha256(sid + "." + uidHash + "." + secret + "." + start)
                            .substring(0, 12).toUpperCase(Locale.ROOT);
                    if (n != rev || detached) return;
                    auth = new AuthState(sid, uidHash, secret, start);
                    cmd = "星织" + code;
                    nextPollAt = 0;
                    sMain.post(() -> {
                        if (n != rev || detached) return;
                        startBtn.setVisibility(View.GONE);
                        uidInput.setEnabled(false);
                        uidInput.setVisibility(View.GONE);
                        copyBtn.setText("复制 " + cmd);
                        copyBtn.setVisibility(View.VISIBLE);
                        lockBtn.setVisibility(View.VISIBLE);
                        Activity a = actRef.get();
                        if (a != null) copyCommand(a);
                        say("请在两分钟内在本房间发送该弹幕（已自动复制）。", false);
                    });
                } catch (Throwable t) {
                    sMain.post(() -> reset("生成指令失败，请重试。"));
                }
            });
        }

        private void setRegion(float[] r) {
            if (r == null || r.length < 4) return;
            if (hasCrop && cropX == r[0] && cropY == r[1] && cropW == r[2] && cropH == r[3]) return;
            cropX = r[0];
            cropY = r[1];
            cropW = r[2];
            cropH = r[3];
            hasCrop = true;
            sMain.post(this::positionOverlay);
        }

        private long planNextPoll(long now) {
            List<String> fList = !TextUtils.isEmpty(currentId) ? following.get(currentId) : null;
            int ahead = 0;
            if (fList != null) {
                for (String id : fList) {
                    if (tables.containsKey(id)) ahead++;
                }
            }
            long margin = Math.min(roundTrip > 800L ? 100L : 300L, Math.max(0L, jitter - 100L));
            if (ahead >= 2) return now + 2250L - margin;
            if (ahead == 1) return now + 1200L - margin;
            if (currentSince == 0L) return now + 600L;
            long left = currentSince + period - now;
            if (left > 300L) return now + Math.max(250L, left - roundTrip - 250L);
            return now + (left < -1000L ? 850L : 350L);
        }

        private static String reasonText(String code) {
            if ("conflict".equals(code)) return "同步标记冲突";
            if ("marker".equals(code)) return "未读到同步条";
            if ("key".equals(code)) return "场次标记不匹配";
            if ("missing".equals(code)) return "等待还原数据";
            if ("region".equals(code)) return "视频区域变化";
            if ("switch".equals(code)) return "播放器切换";
            if ("gpu".equals(code)) return "等待显卡";
            return "画面同步";
        }

        private boolean gap(String code, long now) {
            if (lastOkAt == 0L || now >= goodUntil || auth == null || !active) return false;
            if (gapSince == 0L) {
                gapSince = lastOkAt;
                lastReason = reasonText(code);
            }
            long elapsed = now - gapSince;
            if (elapsed > 180L) setTitle("同步中");
            if (elapsed >= 4000L && !gapMasked) {
                gapMasked = true;
                final String msg = lastReason + (!TextUtils.isEmpty(sessionKey) ? "，若主播移动了视频，请点「更新位置」。" : "，正在重新同步。");
                sMain.post(() -> {
                    showCover(Color.BLACK, "");
                    say(msg, false);
                });
            }
            return true;
        }

        private void recovered(long now) {
            if (gapSince == 0L) return;
            long waited = now - gapSince;
            String reason = lastReason;
            gapSince = 0L;
            lastReason = "";
            if (waited >= 180L) {
                final String diag = "上次同步等待 · " + reason + " " + waited + " 毫秒";
                sMain.post(() -> {
                    if (!detached && diagTv != null) {
                        diagTv.setText(diag);
                        diagTv.setVisibility(View.VISIBLE);
                    }
                });
            }
            if (gapMasked) {
                gapMasked = false;
                lastSize = "";
                sMain.post(this::uncover);
            }
        }

        private void showCover(int bgColor, String text) {
            Activity act = actRef.get();
            if (act == null || detached || trackedVideoView == null || !hasCrop) return;
            ViewGroup container = (trackedVideoView.getParent() instanceof FrameLayout)
                    ? (FrameLayout) trackedVideoView.getParent()
                    : (ViewGroup) act.findViewById(android.R.id.content);
            if (container == null) return;
            if (coverView == null) {
                coverView = new TextView(act);
                coverView.setTag(COVER_TAG);
                coverView.setGravity(Gravity.CENTER);
                coverView.setTextColor(Color.parseColor("#DBE6E3"));
                coverView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                coverView.setClickable(false);
                coverView.setFocusable(false);
            }
            coverView.setBackgroundColor(bgColor);
            coverView.setText(text);
            if (coverView.getParent() != container) {
                if (coverView.getParent() instanceof ViewGroup) {
                    ((ViewGroup) coverView.getParent()).removeView(coverView);
                }
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(1, 1, Gravity.TOP | Gravity.LEFT);
                int idx = (overlayView != null && overlayView.getParent() == container)
                        ? container.indexOfChild(overlayView) + 1
                        : ((trackedVideoView.getParent() == container) ? container.indexOfChild(trackedVideoView) + 1 : -1);
                if (idx >= 0 && idx <= container.getChildCount()) {
                    container.addView(coverView, idx, lp);
                } else {
                    container.addView(coverView, lp);
                }
            }
            positionTargetView(coverView);
        }

        private void protect() {
            if (!active || trackedVideoView == null || !trackedVideoView.isAttachedToWindow() || !hasCrop) return;
            if (overlayView == null || overlayView.getAlpha() < 0.5f) return;
            showCover(Color.parseColor("#101619"), "正在恢复视频…");
        }

        private void uncover() {
            if (coverView != null) {
                ViewGroup p = (ViewGroup) coverView.getParent();
                if (p != null) p.removeView(coverView);
                coverView = null;
            }
        }

        private void pauseRestore(String message) {
            protect();
            clearOverlay();
            setTitle("自动重连中");
            say(message, false);
        }

        private void maybePoll() {
            maybePoll(false);
        }

        private void maybePoll(final boolean manual) {
            if (polling || auth == null || detached) return;
            if (!TextUtils.isEmpty(sessionKey) && !manual) return;
            List<String> missingIds = new ArrayList<>();
            if (TextUtils.isEmpty(sessionKey)) {
                for (String id : wantIds) {
                    if (!tables.containsKey(id)) {
                        missingIds.add(id);
                        if (missingIds.size() >= 2) break;
                    }
                }
            }
            final boolean need = !missingIds.isEmpty();
            final long reqStart = System.currentTimeMillis();
            final String wanted = TextUtils.join(",", missingIds);
            if (!manual && need && wanted.equals(missingKey) && reqStart < missingUntil) return;
            if (!manual && (reqStart < retryAt || (reqStart < nextPollAt && !need))) return;
            if (TextUtils.isEmpty(sessionKey) && !need && !TextUtils.isEmpty(currentId)) {
                missingIds.add(currentId);
            }

            final AuthState curAuth = auth;
            final int n = rev;
            List<String> curFollow = !TextUtils.isEmpty(currentId) ? following.get(currentId) : null;
            final boolean future = !need && !TextUtils.isEmpty(currentId) && currentSince > 0L
                    && (curFollow == null || curFollow.isEmpty())
                    && (reqStart - currentSince >= period - roundTrip - 500L);
            final boolean urgent = need || future || (goodUntil > 0L && goodUntil - reqStart < 4000L);
            final boolean checkProof = verified || (++attempts % 3 == 0);
            polling = true;

            sNetPool.execute(() -> {
                try {
                    JSONObject req = new JSONObject();
                    req.put("rid", TARGET_RID);
                    req.put("sid", curAuth.sid);
                    req.put("uidHash", curAuth.uidHash);
                    req.put("secret", curAuth.secret);
                    req.put("start", curAuth.start);
                    JSONArray idsArr = new JSONArray();
                    for (String id : missingIds) idsArr.put(id);
                    req.put("ids", idsArr);
                    req.put("local", true);

                    JSONObject answer = requestGateway("watch", req.toString(), missingIds, !missingIds.isEmpty(), checkProof, urgent, future);
                    if (n != rev || auth == null || detached) return;

                    long at = System.currentTimeMillis();
                    String state = answer.optString("state", "network");
                    if ("ok".equals(state) && "local".equals(answer.optString("mode", ""))) {
                        String respSid = answer.optString("sid", "");
                        String sk = answer.optString("sessionKey", "");
                        JSONArray rect = answer.optJSONArray("rect");
                        if (!curAuth.sid.equals(respSid) || !sk.matches("^[0-9a-f]{64}$")
                                || answer.optDouble("expiresIn", 0) <= 0 || rect == null || rect.length() != 4) {
                            sMain.post(() -> reset("本场验证数据异常，请重新生成指令。"));
                            return;
                        }
                        if (!TextUtils.isEmpty(sessionKey) && !sk.equals(sessionKey)) {
                            sMain.post(() -> reset("本场密钥已更换，请重新生成并发送指令。"));
                            return;
                        }
                        final boolean refreshing = !TextUtils.isEmpty(sessionKey);
                        final float[] newRect = new float[]{
                                (float) rect.getDouble(0),
                                (float) rect.getDouble(1),
                                (float) rect.getDouble(2),
                                (float) rect.getDouble(3)
                        };
                        if (!refreshing) {
                            tables.clear();
                            regions.clear();
                            following.clear();
                            wantIds.clear();
                            currentId = "";
                            currentSince = 0L;
                            sessionKey = sk;
                            localMatched = false;
                            mismatchFrames = 0;
                            mismatchDuplicates = 0;
                            verified = true;
                            goodUntil = Long.MAX_VALUE;
                        } else if (headCrop != null && (headCrop[0] != newRect[0] || headCrop[1] != newRect[1]
                                || headCrop[2] != newRect[2] || headCrop[3] != newRect[3])) {
                            lastOkAt = 0L;
                            gapSince = 0L;
                            lastSize = "";
                            mismatchFrames = 0;
                            mismatchDuplicates = 0;
                            sMain.post(() -> {
                                if (overlayView != null) overlayView.setAlpha(0f);
                                uncover();
                            });
                        }
                        headCrop = newRect;
                        setRegion(headCrop);
                        sMain.post(() -> {
                            if (n != rev || detached) return;
                            if (copyBtn != null) copyBtn.setVisibility(View.GONE);
                            if (refreshPosBtn != null) refreshPosBtn.setVisibility(View.VISIBLE);
                            if (refreshing) {
                                if (diagTv != null) {
                                    diagTv.setText("已获取主播当前的视频位置。");
                                    diagTv.setVisibility(View.VISIBLE);
                                }
                            } else {
                                say("本场已验证，正在本地还原。", true);
                            }
                            ensureVideoAttached();
                        });
                        return;
                    }
                    if (!TextUtils.isEmpty(sessionKey)) {
                        if ("ended".equals(state) || "expired".equals(state) || "pending".equals(state)) {
                            sMain.post(() -> reset("原场次验证已失效，请重新生成并发送指令。"));
                            return;
                        }
                        sMain.post(() -> {
                            if (!detached && diagTv != null) {
                                diagTv.setText("更新位置失败，仍按原位置本地还原。");
                                diagTv.setVisibility(View.VISIBLE);
                            }
                        });
                        return;
                    }
                    nextPollAt = at + 1250L;
                    if ("pending".equals(state)) {
                        if (verified) {
                            sMain.post(() -> reset("该账号的指令已更新，请重新验证。"));
                        }
                        return;
                    }
                    if ("network".equals(state) || "offline".equals(state)) {
                        if (waitingSince == 0L) waitingSince = at;
                        retryAt = nextPollAt = at + Math.min(2000L, 300L * (++failures));
                        if ("offline".equals(state) && at - waitingSince >= 30000L) {
                            sMain.post(() -> reset("本次直播已结束，请重新验证。"));
                            return;
                        }
                        if ("offline".equals(state) || at >= goodUntil) {
                            final String msg = "offline".equals(state)
                                    ? "主播信号暂时中断，正在等待本场恢复。"
                                    : diagnose(answer.optString("code", "NET"));
                            sMain.post(() -> pauseRestore(msg));
                        }
                        return;
                    }
                    if (!"ok".equals(state)) {
                        final String msg = "expired".equals(state)
                                ? "指令已过期，请重新生成。"
                                : "本次直播授权已结束。";
                        sMain.post(() -> reset(msg));
                        return;
                    }

                    waitingSince = 0L;
                    failures = 0;
                    retryAt = 0L;
                    verified = true;
                    jitter = Math.min(700L, Math.round((3.0 * jitter + Math.abs((at - reqStart) - roundTrip)) / 4.0));
                    roundTrip = Math.max(100L, Math.min(1100L, Math.round((roundTrip + Math.max(0L, at - reqStart)) / 2.0)));
                    long expiresIn = Math.min(answer.optLong("expiresIn", 5000L), 10000L);
                    goodUntil = reqStart + expiresIn;
                    if (at >= goodUntil) {
                        sMain.post(() -> reset("指令已过期，请重新生成。"));
                        return;
                    }

                    JSONArray rect = answer.getJSONArray("rect");
                    headCrop = new float[]{
                            (float) rect.getDouble(0),
                            (float) rect.getDouble(1),
                            (float) rect.getDouble(2),
                            (float) rect.getDouble(3)
                    };

                    JSONArray frames = answer.getJSONArray("frames");
                    for (int i = 0; i < frames.length(); i++) {
                        JSONObject f = frames.getJSONObject(i);
                        String fid = f.getString("id");
                        byte[] bytes = Base64.decode(f.getString("data"), Base64.DEFAULT);
                        int expected = Integer.parseInt(fid.substring(0, 2), 16) > 127 ? 14080 : 3520;
                        if (bytes.length == expected) {
                            tables.put(fid, bytes);
                        }
                    }

                    List<String> frameIds = new ArrayList<>(frames.length());
                    for (int i = 0; i < frames.length(); i++) {
                        JSONObject f = frames.getJSONObject(i);
                        String fid = f.getString("id");
                        frameIds.add(fid);
                        JSONArray fRect = f.optJSONArray("rect");
                        if (fRect != null && fRect.length() == 4) {
                            regions.put(fid, new float[]{
                                    (float) fRect.getDouble(0),
                                    (float) fRect.getDouble(1),
                                    (float) fRect.getDouble(2),
                                    (float) fRect.getDouble(3)
                            });
                        }
                    }
                    for (int i = 0; i < frameIds.size(); i++) {
                        String fid = frameIds.get(i);
                        List<String> nextList = new ArrayList<>();
                        for (int j = i + 1; j < frameIds.size(); j++) nextList.add(frameIds.get(j));
                        List<String> prevList = following.get(fid);
                        if (prevList == null || nextList.size() >= prevList.size()) {
                            following.put(fid, nextList);
                        }
                    }
                    float[] targetRegion = !TextUtils.isEmpty(currentId) ? regions.get(currentId) : null;
                    setRegion(targetRegion != null ? targetRegion : headCrop);
                    boolean gotWanted = false;
                    for (String id : missingIds) {
                        if (tables.containsKey(id)) { gotWanted = true; break; }
                    }
                    if (need && !gotWanted) {
                        if (!wanted.equals(missingKey)) fastRetry = 0;
                        missingKey = wanted;
                        missingUntil = at + Math.min(850L, 150L * (++fastRetry));
                    } else {
                        missingKey = "";
                        missingUntil = 0L;
                        fastRetry = 0;
                    }
                    long leaseCap = goodUntil - Math.min(3000L, Math.round((goodUntil - reqStart) * 0.4));
                    nextPollAt = Math.min(planNextPoll(at), leaseCap);

                    sMain.post(() -> {
                        if (n != rev || detached) return;
                        if (copyBtn != null) copyBtn.setVisibility(View.GONE);
                        ensureVideoAttached();
                    });
                } catch (Throwable t) {
                    Log.w(TAG, "poll error", t);
                } finally {
                    if (n == rev) polling = false;
                }
            });
        }

        private void ensureVideoAttached() {
            Activity act = actRef.get();
            if (act == null || detached || !hasCrop) return;
            View v = findBestVideoView(act.getWindow().getDecorView());
            if (v == null) {
                say("已验证，等待播放器画面…", false);
                return;
            }
            ViewGroup wantContainer = (v.getParent() instanceof FrameLayout)
                    ? (FrameLayout) v.getParent()
                    : (ViewGroup) act.findViewById(android.R.id.content);
            boolean needReattach = (v != trackedVideoView)
                    || overlayView == null
                    || !overlayView.isAttachedToWindow()
                    || overlayView.getParent() != wantContainer;
            if (needReattach) {
                detachVideoListener();
                trackedVideoView = v;
                videoLayoutListener = (view, l, t, r, b, ol, ot, or, ob) -> {
                    if (l != ol || t != ot || r != or || b != ob) {
                        sMain.post(() -> {
                            if (!detached) positionOverlay();
                        });
                    }
                };
                trackedVideoView.addOnLayoutChangeListener(videoLayoutListener);
                attachOverlayView(act, trackedVideoView);
            }
            positionOverlay();
        }

        private void attachOverlayView(Activity act, View videoView) {
            removeOverlayView();
            overlayView = new TextureView(act);
            overlayView.setTag(OVERLAY_TAG);
            overlayView.setClickable(false);
            overlayView.setFocusable(false);
            overlayView.setAlpha(0f);
            overlayView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                @Override
                public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                    glHandler.post(() -> renderer.init(surface));
                }

                @Override
                public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
                    if (width > 0 && height > 0) {
                        surface.setDefaultBufferSize(width, height);
                        glHandler.post(() -> renderer.updateSurface(surface));
                    }
                }

                @Override
                public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                    glHandler.post(() -> renderer.releaseIfMatches(surface));
                    return true;
                }

                @Override
                public void onSurfaceTextureUpdated(SurfaceTexture surface) {}
            });

            ViewGroup container = (videoView.getParent() instanceof FrameLayout)
                    ? (FrameLayout) videoView.getParent()
                    : (ViewGroup) act.findViewById(android.R.id.content);
            if (container != null) {
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(1, 1, Gravity.TOP | Gravity.LEFT);
                int idx = (videoView.getParent() == container) ? container.indexOfChild(videoView) + 1 : -1;
                if (idx >= 0 && idx <= container.getChildCount()) {
                    container.addView(overlayView, idx, lp);
                } else {
                    container.addView(overlayView, lp);
                }
                positionOverlay();
            }
        }

        private void positionOverlay() {
            positionTargetView(overlayView);
            if (coverView != null) positionTargetView(coverView);
        }

        private void positionTargetView(final View target) {
            if (trackedVideoView == null || target == null || !hasCrop) return;
            final ViewGroup parent = (ViewGroup) target.getParent();
            if (parent == null) return;

            if (target.isInLayout() || parent.isInLayout()) {
                target.post(() -> {
                    if (!detached) positionTargetView(target);
                });
                return;
            }

            int vw = trackedVideoView.getWidth();
            int vh = trackedVideoView.getHeight();
            if (vw <= 0 || vh <= 0) return;

            trackedVideoView.getLocationInWindow(vLoc);
            parent.getLocationInWindow(pLoc);

            float[] ec = effectiveCrop(vw, vh);
            int left = (vLoc[0] - pLoc[0]) + Math.round(ec[0] * vw);
            int top = (vLoc[1] - pLoc[1]) + Math.round(ec[1] * vh);
            int w = Math.max(1, Math.round(ec[2] * vw));
            int h = Math.max(1, Math.round(ec[3] * vh));

            ViewGroup.LayoutParams rawLp = target.getLayoutParams();
            if (rawLp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) rawLp;
                boolean gravityFix = false;
                if (lp instanceof FrameLayout.LayoutParams) {
                    FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) lp;
                    if (flp.gravity != (Gravity.TOP | Gravity.LEFT)) {
                        gravityFix = true;
                    }
                }
                boolean lpMismatch = gravityFix || lp.leftMargin != left || lp.topMargin != top
                        || lp.width != w || lp.height != h;
                boolean actualMismatch = target.getWidth() != w || target.getHeight() != h
                        || target.getLeft() != left || target.getTop() != top;
                if (lpMismatch || actualMismatch) {
                    if (lp instanceof FrameLayout.LayoutParams) {
                        FrameLayout.LayoutParams fresh = new FrameLayout.LayoutParams(w, h, Gravity.TOP | Gravity.LEFT);
                        fresh.leftMargin = left;
                        fresh.topMargin = top;
                        target.setLayoutParams(fresh);
                    } else {
                        lp.leftMargin = left;
                        lp.topMargin = top;
                        lp.width = w;
                        lp.height = h;
                        target.setLayoutParams(lp);
                    }
                    target.requestLayout();
                    parent.requestLayout();
                }
            }
        }

        private void captureAndDraw() {
            if (trackedVideoView == null || detached) return;
            if (XingzhiZeroCopyBridge.isActive()) {
                if (overlayView != null && overlayView.getAlpha() > 0f) {
                    sMain.post(() -> { if (overlayView != null) overlayView.setAlpha(0f); });
                }
                return;
            }
            int vw = trackedVideoView.getWidth();
            int vh = trackedVideoView.getHeight();
            if (vw < 240 || vh < 135) return;

            final int slot;
            synchronized (slotLock) {
                if (copyInFlight) return;
                slot = (glBusySlot == 0) ? 1 : 0;
                copyInFlight = true;
            }

            int targetW = vw;
            int targetH = vh;
            boolean isPortrait = trackedVideoView.getResources().getConfiguration().orientation
                    == android.content.res.Configuration.ORIENTATION_PORTRAIT;
            boolean use2k = !isPortrait && XingzhiConfig.isCapture2kEnabled();
            int longEdge = use2k ? 2560 : 1920;
            int shortEdge = use2k ? 1440 : 1080;
            if (vw >= vh) {
                targetW = longEdge;
                targetH = Math.max(1, Math.round((float) longEdge * vh / vw));
            } else {
                targetH = shortEdge;
                targetW = Math.max(1, Math.round((float) shortEdge * vw / vh));
            }
            if (capturePool[slot] == null || capturePool[slot].isRecycled()
                    || capturePool[slot].getWidth() != targetW || capturePool[slot].getHeight() != targetH) {
                final Bitmap oldBmp = capturePool[slot];
                capturePool[slot] = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888);
                if (oldBmp != null && !oldBmp.isRecycled()) {
                    glHandler.post(() -> {
                        if (!oldBmp.isRecycled()) oldBmp.recycle();
                    });
                }
            }

            final Bitmap bmp = capturePool[slot];

            if (trackedVideoView instanceof SurfaceView) {
                SurfaceView sv = (SurfaceView) trackedVideoView;
                Surface surface = sv.getHolder() != null ? sv.getHolder().getSurface() : null;
                if (surface == null || !surface.isValid()) {
                    synchronized (slotLock) { copyInFlight = false; }
                    return;
                }
                try {
                    PixelCopy.request(sv, bmp, copyResult -> {
                        boolean dispatch = false;
                        synchronized (slotLock) {
                            if (copyResult == PixelCopy.SUCCESS && !detached && !paused && glBusySlot == -1) {
                                glBusySlot = slot;
                                dispatch = true;
                            }
                            copyInFlight = false;
                        }
                        if (dispatch) {
                            glHandler.post(() -> renderCaptured(bmp, slot));
                        }
                    }, copyHandler);
                } catch (Throwable t) {
                    synchronized (slotLock) { copyInFlight = false; }
                }
            } else if (trackedVideoView instanceof TextureView) {
                try {
                    TextureView tv = (TextureView) trackedVideoView;
                    if (!tv.isAvailable()) {
                        synchronized (slotLock) { copyInFlight = false; }
                        return;
                    }
                    tv.getBitmap(bmp);
                    boolean dispatch = false;
                    synchronized (slotLock) {
                        if (!detached && !paused && glBusySlot == -1) {
                            glBusySlot = slot;
                            dispatch = true;
                        }
                        copyInFlight = false;
                    }
                    if (dispatch) {
                        glHandler.post(() -> renderCaptured(bmp, slot));
                    }
                } catch (Throwable t) {
                    synchronized (slotLock) { copyInFlight = false; }
                }
            } else {
                synchronized (slotLock) { copyInFlight = false; }
            }
        }

        private void renderCaptured(Bitmap bmp, int slot) {
            try {
                if (detached || paused || !hasCrop || System.currentTimeMillis() >= goodUntil) return;
                final String sk = sessionKey;
                XingzhiRenderer.DrawResult info = renderer.draw(bmp, cropX, cropY, cropW, cropH, tables, wantIds, detailMode, regions, sk, XingzhiConfig.isEnhanceEnabled());
                long nowFps = System.currentTimeMillis();
                if (pcFpsWindowStart == 0L) pcFpsWindowStart = nowFps;
                pcFpsCount++;
                if (nowFps - pcFpsWindowStart >= 1000L) {
                    pcFps = Math.round(pcFpsCount * 1000f / (nowFps - pcFpsWindowStart));
                    pcFpsWindowStart = nowFps;
                    pcFpsCount = 0;
                }
                handleDrawResult(info);
            } finally {
                synchronized (slotLock) {
                    if (glBusySlot == slot) glBusySlot = -1;
                }
            }
        }

        private void handleDrawResult(XingzhiRenderer.DrawResult info) {
            if (info == null || detached || paused || !hasCrop) return;
            final String sk = sessionKey;
            long now = System.currentTimeMillis();
                if (now >= goodUntil) {
                    sMain.post(() -> pauseRestore("验证连接暂时中断，正在自动恢复。"));
                    return;
                }
                if (!TextUtils.isEmpty(sk)) {
                    if ("key".equals(info.issue)) {
                        if (mismatchFrames == 0 || now - mismatchLast > 1000L) {
                            mismatchSince = now;
                            mismatchFrames = 0;
                            mismatchDuplicates = 0;
                        }
                        mismatchLast = now;
                        mismatchFrames++;
                        if (info.copies == 2) mismatchDuplicates++;
                        if (localMatched && mismatchFrames >= 8
                                && (now - mismatchSince) >= (mismatchDuplicates >= 4 ? 3200L : 6500L)) {
                            sMain.post(() -> reset("场次标记已变化。请重新生成指令，并在本房间发送一条弹幕。"));
                            return;
                        }
                    } else {
                        mismatchFrames = 0;
                        mismatchDuplicates = 0;
                    }
                }
                if (info.issue == null) {
                    if (!TextUtils.isEmpty(sk)) localMatched = true;
                    wantIds.clear();
                    recovered(now);
                    lastOkAt = now;
                    missingKey = "";
                    missingUntil = 0L;
                    fastRetry = 0;
                    if (use169Fit != info.used169Fit) {
                        use169Fit = info.used169Fit;
                        sMain.post(this::positionOverlay);
                    }
                    if (info.id != null && !info.id.equals(currentId)) {
                        long span = now - currentSince;
                        if (currentSince > 0L && span >= 1450L && span <= 2250L) {
                            period = Math.round((3.0 * period + span) / 4.0);
                        }
                        currentSince = now;
                        currentId = info.id;
                        float[] r = regions.get(currentId);
                        if (r != null) setRegion(r);
                        List<String> fList = following.get(currentId);
                        if (fList == null || fList.isEmpty()) {
                            nextPollAt = Math.min(nextPollAt, planNextPoll(now));
                        }
                    }
                    final String sizeStr = info.width + " × " + info.height;
                    final boolean zcOn = XingzhiZeroCopyBridge.isActive();
                    final int liveFps = zcOn ? XingzhiZeroCopyBridge.getFps() : pcFps;
                    final String zcTag = zcOn ? "零拷贝" : ("PC回退(" + XingzhiZeroCopyBridge.getDiagStatus() + ")");
                    final String wantTitle = zcTag + (liveFps > 0 ? " " + liveFps + "fps" : "");
                    if (!uiRestoredVisible || !active || !wantTitle.equals(lastUiTitle) || !sizeStr.equals(lastSize) || gapMasked) {
                        sMain.post(() -> {
                            if (detached || overlayView == null) return;
                            if (XingzhiZeroCopyBridge.isActive()) {
                                if (overlayView.getAlpha() > 0f) overlayView.setAlpha(0f);
                            } else if (overlayView.getAlpha() < 1f) {
                                overlayView.setAlpha(1f);
                                lastPosCheckAt = System.currentTimeMillis();
                                positionOverlay();
                            }
                            uiRestoredVisible = true;
                            if (coverView != null) uncover();
                            if (!active) { active = true; setCollapsed(true); }
                            updatePanelAppearance();
                            if (!wantTitle.equals(lastUiTitle)) { lastUiTitle = wantTitle; setTitle(wantTitle); }
                            if (!sizeStr.equals(lastSize)) { lastSize = sizeStr; say("只还原视频区域 · " + sizeStr, true); }
                        });
                    }
                } else {
                    if ("region".equals(info.issue) && info.id != null) {
                        currentId = info.id;
                        float[] r = regions.get(currentId);
                        if (r != null) setRegion(r);
                    }
                    if ("marker".equals(info.issue) && (lastOkAt == 0L || now - lastOkAt > 250L)) {
                        currentId = "";
                        currentSince = 0L;
                        if (headCrop != null) setRegion(headCrop);
                    } else if (!"marker".equals(info.issue) && use169Fit != info.used169Fit) {
                        use169Fit = info.used169Fit;
                        sMain.post(this::positionOverlay);
                    }
                    if (TextUtils.isEmpty(sk) && ("missing".equals(info.issue) || "conflict".equals(info.issue)) && !polling) {
                        sMain.post(() -> maybePoll(false));
                    }
                    if (gap(info.issue, now)) return;
                    uiRestoredVisible = false;
                    lastUiTitle = "";
                    lastSize = "";
                    sMain.post(() -> {
                        if (detached) return;
                        if (overlayView != null) overlayView.setAlpha(0f);
                        uncover();
                        setTitle("已验证");
                        if (!TextUtils.isEmpty(sessionKey) && "key".equals(info.issue)) {
                            say("正在等待本场画面。若已换场，请关闭还原后重新生成并发送指令。", false);
                        } else if (!TextUtils.isEmpty(sessionKey) && "marker".equals(info.issue)) {
                            say("未读到同步条。请选高清或原画，若主播移动视频，请点「更新位置」。", false);
                        } else {
                            say("marker".equals(info.issue)
                                    ? "未读到同步条，请选高清或原画并保留完整视频。"
                                    : "正在同步视频…", false);
                        }
                    });
                }
        }

        private View findBestVideoView(View root) {
            View best = null;
            int bestArea = 0;
            List<View> queue = new ArrayList<>();
            queue.add(root);
            for (int i = 0; i < queue.size(); i++) {
                View v = queue.get(i);
                if (v == null || v.getVisibility() != View.VISIBLE) continue;
                if (OVERLAY_TAG.equals(v.getTag())) continue;
                if (v instanceof SurfaceView || v instanceof TextureView) {
                    if (!v.isShown()) continue;
                    if (v instanceof SurfaceView) {
                        SurfaceView sv = (SurfaceView) v;
                        Surface sf = sv.getHolder() != null ? sv.getHolder().getSurface() : null;
                        if (sf == null || !sf.isValid()) continue;
                    }
                    int w = v.getWidth();
                    int h = v.getHeight();
                    if (w > 240 && h > 135 && w * h > bestArea) {
                        bestArea = w * h;
                        best = v;
                    }
                }
                if (v instanceof ViewGroup) {
                    ViewGroup vg = (ViewGroup) v;
                    for (int c = 0; c < vg.getChildCount(); c++) {
                        queue.add(vg.getChildAt(c));
                    }
                }
            }
            return best;
        }

        private void clearOverlay() {
            uiRestoredVisible = false;
            lastUiTitle = "";
            if (overlayView != null) overlayView.setAlpha(0f);
            tables.clear();
            regions.clear();
            following.clear();
            wantIds.clear();
            missingKey = "";
            missingUntil = 0L;
            fastRetry = 0;
            goodUntil = 0;
            hasCrop = false;
            headCrop = null;
            currentId = "";
            currentSince = 0L;
            period = 2000L;
            lastOkAt = 0L;
            gapSince = 0L;
            lastReason = "";
            gapMasked = false;
            lastSize = "";
            sessionKey = "";
            localMatched = false;
            mismatchSince = 0L;
            mismatchLast = 0L;
            mismatchFrames = 0;
            mismatchDuplicates = 0;
        }

        private void detachVideoListener() {
            if (trackedVideoView != null && videoLayoutListener != null) {
                trackedVideoView.removeOnLayoutChangeListener(videoLayoutListener);
            }
            trackedVideoView = null;
            videoLayoutListener = null;
        }

        private void removeOverlayView() {
            if (overlayView != null) {
                ViewGroup p = (ViewGroup) overlayView.getParent();
                if (p != null) p.removeView(overlayView);
                overlayView = null;
            }
        }

        private void reset(String reason) {
            rev++;
            auth = null;
            cmd = "";
            nextPollAt = 0;
            active = false;
            polling = false;
            verified = false;
            waitingSince = 0L;
            failures = 0;
            attempts = 0;
            retryAt = 0L;
            fastRetry = 0;
            roundTrip = 300L;
            jitter = 0L;
            clearOverlay();
            uncover();
            if (diagTv != null) {
                diagTv.setText("");
                diagTv.setVisibility(View.GONE);
            }
            if (copyBtn != null) copyBtn.setVisibility(View.GONE);
            if (refreshPosBtn != null) refreshPosBtn.setVisibility(View.GONE);
            if (lockBtn != null) lockBtn.setVisibility(View.GONE);
            if (startBtn != null) {
                startBtn.setVisibility(View.VISIBLE);
                startBtn.setEnabled(true);
            }
            if (uidInput != null) { uidInput.setEnabled(true); uidInput.setVisibility(View.VISIBLE); }
            setTitle("视频解锁");
            setCollapsed(false);
            say(reason, false);
        }

        @Override public boolean isRestoreActive() { return !detached && !paused && auth != null && hasCrop && System.currentTimeMillis() < goodUntil; }
        @Override public float getCropX() { return cropX; }
        @Override public float getCropY() { return cropY; }
        @Override public float getCropW() { return cropW; }
        @Override public float getCropH() { return cropH; }
        @Override public Map<String, byte[]> getTables() { return tables; }
        @Override public Set<String> getWantIds() { return wantIds; }
        @Override public int getDetailMode() { return detailMode; }
        @Override public Map<String, float[]> getRegions() { return regions; }
        @Override public String getSessionKey() { return sessionKey; }
        @Override public void onZeroCopyDrawResult(XingzhiRenderer.DrawResult result) { handleDrawResult(result); }

        void detach() {
            detached = true;
            XingzhiZeroCopyBridge.setFrameProvider(null);
            if (sSession == this) sInTargetRoom = false;
            sMain.removeCallbacks(pollTicker);
            stopFrameLoop();
            detachVideoListener();
            uncover();
            removeOverlayView();
            if (panelRoot != null) {
                ViewGroup p = (ViewGroup) panelRoot.getParent();
                if (p != null) p.removeView(panelRoot);
                panelRoot = null;
            }
            glHandler.post(() -> {
                renderer.release();
                for (int i = 0; i < capturePool.length; i++) {
                    if (capturePool[i] != null && !capturePool[i].isRecycled()) {
                        capturePool[i].recycle();
                        capturePool[i] = null;
                    }
                }
                glThread.quitSafely();
            });
            copyThread.quitSafely();
        }
    }

    private static JSONObject requestGateway(String type, String body) {
        return requestGateway(type, body, Collections.emptyList(), false, false, false, false);
    }

    private static boolean hasAnyWantedId(JSONObject r, List<String> ids) {
        if (r == null) return false;
        JSONArray frames = r.optJSONArray("frames");
        if (frames == null) return false;
        for (int i = 0; i < frames.length(); i++) {
            JSONObject f = frames.optJSONObject(i);
            if (f != null && ids.contains(f.optString("id", ""))) return true;
        }
        return false;
    }

    private static boolean isUsefulAnswer(String type, JSONObject r, List<String> ids,
                                          boolean need, boolean checkProof, boolean future) {
        if (r == null) return false;
        String st = r.optString("state", "network");
        if ("status".equals(type)) return "online".equals(st);
        if (!"ok".equals(st)) return "pending".equals(st) && !checkProof;
        if (!need) return true;
        JSONArray frames = r.optJSONArray("frames");
        if (frames != null) {
            for (int i = 0; i < frames.length(); i++) {
                JSONObject f = frames.optJSONObject(i);
                if (f != null && ids.contains(f.optString("id", "")) && (!future || i + 1 < frames.length())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static JSONObject offlineProof() {
        JSONObject off = new JSONObject();
        try {
            off.put("state", "offline");
            off.put("code", "PROOF");
        } catch (Throwable ignored) {}
        return off;
    }

    private static JSONObject requestGateway(final String type, final String body,
                                             final List<String> ids, final boolean need,
                                             final boolean checkProof, final boolean urgent, final boolean future) {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<JSONObject> finalRes = new AtomicReference<>();
        final AtomicReference<JSONObject> primaryRef = new AtomicReference<>();
        final AtomicReference<JSONObject> backupRef = new AtomicReference<>();
        final AtomicBoolean[] started = {new AtomicBoolean(false), new AtomicBoolean(false)};
        final AtomicBoolean graceScheduled = new AtomicBoolean(false);
        final Object lock = new Object();
        final boolean initial = "status".equals(type);
        String[] directEps = XingzhiScriptRuntime.get(null).endpoints;
        if (directEps != null && directEps.length == 1) {
            return postJson(type, directEps[0] + type, body, initial ? 5500 : 2800);
        }
        final long nowMs = System.currentTimeMillis();
        final int first = (nowMs < sFailoverUntil || ("watch".equals(type) && (urgent || future) && nowMs < sPreferOriginUntil)) ? 1 : 0;

        final Runnable[] startIdx = new Runnable[2];
        for (int idx = 0; idx < 2; idx++) {
            final int index = idx;
            startIdx[idx] = () -> {
                if (!started[index].compareAndSet(false, true) || finalRes.get() != null) return;
                sGatePool.execute(() -> {
                    String[] eps = XingzhiScriptRuntime.get(null).endpoints;
                    String ep = eps[index < eps.length ? index : 0];
                    JSONObject r = postJson(type, ep + type, body, initial ? 5500 : 2800);
                    boolean triggerOther = false;
                    boolean scheduleGrace = false;
                    synchronized (lock) {
                        if (finalRes.get() != null) return;
                        if (index == 0) primaryRef.set(r); else backupRef.set(r);
                        String st = r.optString("state", "network");
                        if (index == 1 && "watch".equals(type)
                                && ("pending".equals(st) || "expired".equals(st) || "ended".equals(st) || "offline".equals(st))) {
                            finalRes.set(r);
                            latch.countDown();
                            return;
                        }
                        if (isUsefulAnswer(type, r, ids, need, checkProof, future)) {
                            if (urgent && "ok".equals(st)) {
                                sPreferOriginUntil = (index == 1) ? (System.currentTimeMillis() + 20000L) : 0L;
                            }
                            if ("ok".equals(st) || "online".equals(st)) {
                                if (index == 0) {
                                    sFailoverUntil = 0L;
                                } else if (first == 0 && (primaryRef.get() == null || "network".equals(primaryRef.get().optString("state", "network")))) {
                                    sFailoverUntil = System.currentTimeMillis() + 15000L;
                                }
                            }
                            finalRes.set(r);
                            latch.countDown();
                            return;
                        }
                        triggerOther = true;
                        if (future && "ok".equals(st) && hasAnyWantedId(r, ids) && graceScheduled.compareAndSet(false, true)) {
                            scheduleGrace = true;
                        }
                        JSONObject p = primaryRef.get();
                        JSONObject b = backupRef.get();
                        if (p != null && b != null) {
                            String pst = p.optString("state", "network");
                            String bst = b.optString("state", "network");
                            JSONArray pFrames = p.optJSONArray("frames");
                            JSONArray bFrames = b.optJSONArray("frames");
                            if ("ok".equals(bst) && "ok".equals(pst)
                                    && (bFrames == null || bFrames.length() == 0)
                                    && (pFrames != null && pFrames.length() > 0)) {
                                finalRes.set(p);
                            } else if (!"network".equals(bst)) {
                                finalRes.set(b);
                            } else if (checkProof && ("pending".equals(pst) || "expired".equals(pst))) {
                                finalRes.set(offlineProof());
                            } else {
                                finalRes.set("network".equals(pst)
                                        ? failed(p.optString("code", "NET") + "/" + b.optString("code", "NET"))
                                        : p);
                            }
                            latch.countDown();
                            return;
                        }
                    }
                    if (triggerOther) startIdx[1 - index].run();
                    if (scheduleGrace) {
                        sMain.postDelayed(() -> {
                            synchronized (lock) {
                                if (finalRes.get() == null) {
                                    finalRes.set(r);
                                    latch.countDown();
                                }
                            }
                        }, 200L);
                    }
                });
            };
        }

        startIdx[first].run();
        long hedgeMs = urgent ? 250L : 650L;
        try {
            if (!latch.await(hedgeMs, TimeUnit.MILLISECONDS)) {
                startIdx[1 - first].run();
                latch.await((initial ? 6400L : 3900L) - hedgeMs, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException ignored) {}

        JSONObject out = finalRes.get();
        if (out != null) return out;
        JSONObject b = backupRef.get();
        JSONObject p = primaryRef.get();
        if (b == null && checkProof && p != null) {
            String pst = p.optString("state", "network");
            if ("pending".equals(pst) || "expired".equals(pst)) return offlineProof();
        }
        if (b != null && !"network".equals(b.optString("state", "network"))) return b;
        if (p != null && !"network".equals(p.optString("state", "network"))) return p;
        return failed("TIME");
    }

    private static JSONObject postJson(String type, String urlStr, String data, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("POST");
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Content-Type", "application/json");
            byte[] out = data.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(out);
            }
            int status = conn.getResponseCode();
            if (status != 200) return failed("HTTP" + status);
            InputStream is = conn.getInputStream();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
            JSONObject jsDecoded = XingzhiScriptRuntime.decodeWithJs(XingzhiScriptRuntime.get(null), type, status, sb.toString());
            if (jsDecoded != null) return jsDecoded;
            return decodeResponse(type, sb.toString());
        } catch (java.net.SocketTimeoutException e) {
            return failed("TIME");
        } catch (Throwable t) {
            return failed("NET");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static JSONObject decodeResponse(String type, String raw) {
        try {
            JSONObject obj = new JSONObject(raw);
            String state = obj.optString("state", "");
            if ("offline".equals(state)) return obj;
            if ("status".equals(type)) {
                if ("online".equals(state)
                        && obj.optString("sid", "").matches("^[0-9a-f]{16}$")
                        && obj.has("now")) {
                    return obj;
                }
            } else {
                if ("ended".equals(state) || "expired".equals(state) || "pending".equals(state)) {
                    return obj;
                }
                if (obj.has("mode") || obj.has("sessionKey")) {
                    if ("ok".equals(state)
                            && "local".equals(obj.optString("mode", ""))
                            && obj.optString("sid", "").matches("^[0-9a-f]{16}$")
                            && obj.optString("sessionKey", "").matches("^[0-9a-f]{64}$")
                            && obj.optDouble("expiresIn", 0) > 0) {
                        JSONArray rect = obj.optJSONArray("rect");
                        JSONArray frames = obj.optJSONArray("frames");
                        if (rect != null && rect.length() == 4 && frames != null && frames.length() == 0) {
                            return obj;
                        }
                    }
                    return failed("DATA");
                }
                if ("ok".equals(state) && obj.optDouble("expiresIn", 0) > 0) {
                    JSONArray rect = obj.optJSONArray("rect");
                    JSONArray frames = obj.optJSONArray("frames");
                    if (rect != null && rect.length() == 4 && frames != null && frames.length() <= 4) {
                        return obj;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return failed("DATA");
    }

    private static JSONObject failed(String code) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("state", "network");
            obj.put("code", code);
        } catch (Throwable ignored) {}
        return obj;
    }

    private static String diagnose(String code) {
        if (code == null) code = "DATA";
        if (code.contains("HTTP403")) return "验证请求被拒绝，请检查网络（" + code + "）。";
        if (code.contains("TIME")) return "验证连接超时，请稍后重试（" + code + "）。";
        if (code.contains("DATA")) return "验证响应异常，请重进直播间重试（" + code + "）。";
        return "验证连接失败，请检查网络（" + code + "）。";
    }

    private static String sha256(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return hex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        }
        return sb.toString();
    }

    private static int dp(Context ctx, int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics()));
    }
}
