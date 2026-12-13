package io.github.spingday97.xingzhizc;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.javascript.Function;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


/**
 * 星织脚本热更新运行时（A+B 融合架构）：
 * - A 层：从导入的 .txt 提取 GLSL Shader、网关端点、inset、版本号，原生 GLES3 动态编译
 * - B 层：通过纯 Java Rhino 引擎运行 .txt 中的 readMarker / decode 协议逻辑，异常自动回退内置 2.0.7
 */
public final class XingzhiScriptRuntime {
    private static final String TAG = "DouyuPlus_XingzhiRT";
    public static final String BUILTIN_VERSION = "2.3.0";
    public static final String[] BUILTIN_ENDPOINTS = {
            "https://139.224.198.64/xingzhi/v2/"
    };

    private static volatile Snapshot sCached;
    private static final Object sDecodeLock = new Object();
    private static String sDecodeCompiledSrc = null;
    private static Scriptable sDecodeScope = null;
    private static Function sDecodeRunner = null;

    public static final class Snapshot {
        public final boolean imported;
        public final String version;
        public final String[] endpoints;
        public final String fragmentCommon;
        public final String samplePass;
        public final String displayPass;
        public final float inset;
        public final String readMarkerJs;
        public final String decodeBundleJs;
        public final boolean hasShaderOverride;
        public final boolean jsMarkerReady;
        public final boolean jsDecodeReady;

        Snapshot(boolean imported, String version, String[] endpoints,
                 String fragmentCommon, String samplePass, String displayPass, float inset,
                 String readMarkerJs, String decodeBundleJs,
                 boolean jsMarkerReady, boolean jsDecodeReady) {
            this.imported = imported;
            this.version = version;
            this.endpoints = endpoints;
            this.fragmentCommon = fragmentCommon;
            this.samplePass = samplePass;
            this.displayPass = displayPass;
            this.inset = inset;
            this.readMarkerJs = readMarkerJs;
            this.decodeBundleJs = decodeBundleJs;
            this.hasShaderOverride = !TextUtils.isEmpty(fragmentCommon)
                    && !TextUtils.isEmpty(samplePass)
                    && !TextUtils.isEmpty(displayPass);
            this.jsMarkerReady = jsMarkerReady;
            this.jsDecodeReady = jsDecodeReady;
        }

        public String summary() {
            if (!imported) {
                return "内置 " + BUILTIN_VERSION;
            }
            return "热更新 " + version
                    + "（Shader " + (hasShaderOverride ? "✓" : "内置")
                    + " · 网关 " + endpoints.length
                    + " · JS协议 " + ((jsMarkerReady || jsDecodeReady) ? "✓" : "内置") + "）";
        }
    }

    public static final class MarkerBridgeResult {
        public String issue;
        public String id;
        public boolean fine;
        public boolean detected;
    }

    public static final class JsTableLookup {
        private final Map<String, byte[]> tables;

        public JsTableLookup(Map<String, byte[]> tables) {
            this.tables = tables;
        }

        public boolean has(String id) {
            return id != null && tables != null && tables.containsKey(id);
        }
    }

    /**
     * 供 XingzhiGL 单线程复用的 Rhino readMarker 执行器。
     */
    public static final class JsMarkerEngine {
        private org.mozilla.javascript.Context rhinoCtx;
        private Scriptable scope;
        private Function runner;
        private boolean broken = false;

        public boolean init(String readMarkerJs) {
            release();
            if (TextUtils.isEmpty(readMarkerJs)) return false;
            try {
                rhinoCtx = org.mozilla.javascript.Context.enter();
                rhinoCtx.setOptimizationLevel(-1);
                rhinoCtx.setLanguageVersion(org.mozilla.javascript.Context.VERSION_ES6);
                scope = rhinoCtx.initStandardObjects();
                String shim = normalizeForRhino(readMarkerJs)
                        + "\nfunction __runReadMarker(row, lookup) {"
                        + "  var w = new Set();"
                        + "  var res = readMarker(row, null, {"
                        + "    want: w,"
                        + "    tables: { has: function(id){ return Boolean(lookup.has(String(id))); } }"
                        + "  });"
                        + "  return JSON.stringify({"
                        + "    issue: res && res.issue ? String(res.issue) : null,"
                        + "    fine: Boolean(res && res.fine),"
                        + "    id: res && res.id ? String(res.id) : null,"
                        + "    want: Array.from(w)"
                        + "  });"
                        + "}\n";
                rhinoCtx.evaluateString(scope, shim, "xingzhi_marker.js", 1, null);
                Object fn = scope.get("__runReadMarker", scope);
                if (fn instanceof Function) {
                    runner = (Function) fn;
                    broken = false;
                    return true;
                }
            } catch (Throwable t) {
                Log.w(TAG, "Init Rhino marker engine failed, using built-in", t);
            }
            release();
            return false;
        }

        public MarkerBridgeResult run(int[] rowUnsigned, Map<String, byte[]> tables, Set<String> wantIds) {
            if (broken || rhinoCtx == null || runner == null) return null;
            try {
                Object jsRow = org.mozilla.javascript.Context.javaToJS(rowUnsigned, scope);
                Object jsLookup = org.mozilla.javascript.Context.javaToJS(new JsTableLookup(tables), scope);
                Object raw = runner.call(rhinoCtx, scope, scope, new Object[]{jsRow, jsLookup});
                String jsonStr = org.mozilla.javascript.Context.toString(raw);
                JSONObject obj = new JSONObject(jsonStr);
                wantIds.clear();
                JSONArray wantArr = obj.optJSONArray("want");
                boolean detected = false;
                if (wantArr != null) {
                    for (int i = 0; i < wantArr.length(); i++) {
                        String id = wantArr.optString(i, "");
                        if (!TextUtils.isEmpty(id)) {
                            wantIds.add(id);
                            detected = true;
                        }
                    }
                }
                MarkerBridgeResult out = new MarkerBridgeResult();
                out.issue = obj.isNull("issue") ? null : obj.optString("issue", null);
                out.id = obj.isNull("id") ? null : obj.optString("id", null);
                out.fine = obj.optBoolean("fine", false);
                out.detected = detected || out.id != null;
                return out;
            } catch (Throwable t) {
                Log.w(TAG, "Rhino marker run failed, falling back to built-in", t);
                broken = true;
                return null;
            }
        }

        public void release() {
            runner = null;
            scope = null;
            if (rhinoCtx != null) {
                try {
                    org.mozilla.javascript.Context.exit();
                } catch (Throwable ignored) {}
                rhinoCtx = null;
            }
        }
    }

    public static Snapshot get(Context context) {
        Snapshot snap = sCached;
        if (snap != null) return snap;
        if (context == null) return builtinSnapshot();
        String raw = XingzhiConfig.getScriptRaw(context);
        if (TextUtils.isEmpty(raw)) {
            snap = builtinSnapshot();
        } else {
            snap = parseInternal(raw, true);
            if (!snap.imported) {
                snap = builtinSnapshot();
            }
        }
        sCached = snap;
        return snap;
    }

    public static Snapshot importScript(Context context, String rawText) {
        if (TextUtils.isEmpty(rawText) || rawText.length() > 512 * 1024) {
            return null;
        }
        Snapshot parsed = parseInternal(rawText, true);
        if (!parsed.imported) {
            return null;
        }
        XingzhiConfig.setScriptRaw(context, rawText);
        synchronized (sDecodeLock) {
            sDecodeCompiledSrc = null;
            sDecodeScope = null;
            sDecodeRunner = null;
        }
        sCached = parsed;
        return parsed;
    }

    public static Snapshot clearImported(Context context) {
        XingzhiConfig.setScriptRaw(context, "");
        synchronized (sDecodeLock) {
            sDecodeCompiledSrc = null;
            sDecodeScope = null;
            sDecodeRunner = null;
        }
        Snapshot def = builtinSnapshot();
        sCached = def;
        return def;
    }

    public static JSONObject decodeWithJs(Snapshot snap, String type, int status, String rawBody) {
        if (snap == null || !snap.jsDecodeReady || TextUtils.isEmpty(snap.decodeBundleJs)) {
            return null;
        }
        synchronized (sDecodeLock) {
            org.mozilla.javascript.Context cx = org.mozilla.javascript.Context.enter();
            try {
                cx.setOptimizationLevel(-1);
                cx.setLanguageVersion(org.mozilla.javascript.Context.VERSION_ES6);
                if (sDecodeRunner == null || !snap.decodeBundleJs.equals(sDecodeCompiledSrc)) {
                    Scriptable sc = cx.initStandardObjects();
                    String code = normalizeForRhino(snap.decodeBundleJs)
                            + "\nfunction __runDecode(t, st, raw) { return JSON.stringify(decode(t, st, raw)); }\n";
                    cx.evaluateString(sc, code, "xingzhi_decode.js", 1, null);
                    Object fn = sc.get("__runDecode", sc);
                    if (!(fn instanceof Function)) return null;
                    sDecodeScope = sc;
                    sDecodeRunner = (Function) fn;
                    sDecodeCompiledSrc = snap.decodeBundleJs;
                }
                Object out = sDecodeRunner.call(cx, sDecodeScope, sDecodeScope, new Object[]{type, status, rawBody});
                String jsonStr = org.mozilla.javascript.Context.toString(out);
                if (TextUtils.isEmpty(jsonStr)) return null;
                return new JSONObject(jsonStr);
            } catch (Throwable t) {
                Log.w(TAG, "Rhino decode failed, falling back to built-in", t);
                sDecodeRunner = null;
                return null;
            } finally {
                org.mozilla.javascript.Context.exit();
            }
        }
    }

    private static Snapshot builtinSnapshot() {
        return new Snapshot(false, BUILTIN_VERSION, BUILTIN_ENDPOINTS,
                null, null, null, 2.5f, null, null, false, false);
    }

    private static Snapshot parseInternal(String raw, boolean testJs) {
        String version = extractGroup(raw, "@version\\s+([0-9A-Za-z._-]+)");
        String fragment = extractBacktickConst(raw, "fragment");
        String samplePass = extractBacktickConst(raw, "samplePass");
        String displayPass = extractBacktickConst(raw, "displayPass");

        List<String> epList = new ArrayList<>();
        String epBlock = extractGroup(raw, "const\\s+endpoints\\s*=\\s*\\[([^\\]]+)\\]");
        if (!TextUtils.isEmpty(epBlock)) {
            Matcher m = Pattern.compile("['\"](https://[^'\"]+)['\"]").matcher(epBlock);
            while (m.find()) {
                String u = m.group(1);
                if (!TextUtils.isEmpty(u)) epList.add(u);
            }
        }
        if (epList.isEmpty()) {
            String singleEp = extractGroup(raw, "const\\s+endpoint\\s*=\\s*['\"](https://[^'\"]+)['\"]");
            if (!TextUtils.isEmpty(singleEp)) {
                epList.add(singleEp);
            }
        }
        String[] endpoints = epList.isEmpty() ? BUILTIN_ENDPOINTS : epList.toArray(new String[0]);

        float inset = 2.5f;
        String insetStr = extractGroup(raw, "soften\\?\\s*([0-9.]+)\\s*:");
        if (!TextUtils.isEmpty(insetStr)) {
            try {
                float v = Float.parseFloat(insetStr);
                if (v >= 0f && v <= 8f) inset = v;
            } catch (Throwable ignored) {}
        }

        String readMarkerJs = extractJsFunction(raw, "function readMarker(");
        String validRectJs = extractJsFunction(raw, "function validRect(");
        String decodeJs = extractJsFunction(raw, "function decode(");
        String decodeBundle = null;
        if (!TextUtils.isEmpty(decodeJs)) {
            StringBuilder sb = new StringBuilder();
            sb.append("function failed(code){ return {state:'network', code:code}; }\n");
            if (!TextUtils.isEmpty(validRectJs)) {
                sb.append(validRectJs).append("\n");
            }
            sb.append(decodeJs).append("\n");
            decodeBundle = sb.toString();
        }

        boolean looksValid = !TextUtils.isEmpty(version)
                || !TextUtils.isEmpty(displayPass)
                || !epList.isEmpty()
                || !TextUtils.isEmpty(readMarkerJs);
        if (!looksValid) {
            return builtinSnapshot();
        }

        boolean jsMarkerReady = false;
        boolean jsDecodeReady = false;
        if (testJs) {
            if (!TextUtils.isEmpty(readMarkerJs)) {
                JsMarkerEngine probe = new JsMarkerEngine();
                try {
                    if (probe.init(readMarkerJs)) {
                        int[] zeros = new int[320];
                        Set<String> w0 = new java.util.HashSet<>();
                        MarkerBridgeResult r0 = probe.run(zeros, java.util.Collections.emptyMap(), w0);

                        int[] sampleRow = new int[320];
                        int[] testBytes = {0x81, 0x23, 0x45, 0x67, 0x89};
                        for (int half = 0; half < 2; half++) {
                            for (int i = 0; i < 40; i++) {
                                int bit = ((testBytes[i >> 3] & (128 >> (i % 8))) != 0) ? 255 : 0;
                                int j = (half * 40 + i) * 4;
                                sampleRow[j] = bit;
                                sampleRow[j + 1] = bit;
                                sampleRow[j + 2] = bit;
                                sampleRow[j + 3] = 255;
                            }
                        }
                        Set<String> wMiss = new java.util.HashSet<>();
                        MarkerBridgeResult rMiss = probe.run(sampleRow, java.util.Collections.emptyMap(), wMiss);

                        java.util.Map<String, byte[]> fakeTables = new java.util.HashMap<>();
                        fakeTables.put("8123456789", new byte[1]);
                        Set<String> wHit = new java.util.HashSet<>();
                        MarkerBridgeResult rHit = probe.run(sampleRow, fakeTables, wHit);

                        jsMarkerReady = (r0 != null && "marker".equals(r0.issue))
                                && (rMiss != null && "missing".equals(rMiss.issue) && wMiss.contains("8123456789"))
                                && (rHit != null && rHit.issue == null && "8123456789".equals(rHit.id) && rHit.fine);
                    }
                } finally {
                    probe.release();
                }
            }
            if (!TextUtils.isEmpty(decodeBundle)) {
                Snapshot tmp = new Snapshot(true, version != null ? version : "custom", endpoints,
                        fragment, samplePass, displayPass, inset, readMarkerJs, decodeBundle, false, true);
                JSONObject test = decodeWithJs(tmp, "status", 200, "{\"state\":\"offline\"}");
                jsDecodeReady = (test != null && "offline".equals(test.optString("state")));
            }
        }

        return new Snapshot(
                true,
                !TextUtils.isEmpty(version) ? version : "custom",
                endpoints,
                fragment,
                samplePass,
                displayPass,
                inset,
                jsMarkerReady ? readMarkerJs : null,
                jsDecodeReady ? decodeBundle : null,
                jsMarkerReady,
                jsDecodeReady
        );
    }

    private static final String RHINO_POLYFILL =
            "if(typeof Uint8Array!=='undefined'&&!Uint8Array.prototype.some){"
            + "Uint8Array.prototype.some=function(fn,t){for(var i=0;i<this.length;i++){if(fn.call(t,this[i],i,this))return true;}return false;};}"
            + "if(typeof Uint8Array!=='undefined'&&!Uint8Array.prototype.every){"
            + "Uint8Array.prototype.every=function(fn,t){for(var i=0;i<this.length;i++){if(!fn.call(t,this[i],i,this))return false;}return true;};}\n";

    private static String normalizeForRhino(String js) {
        if (js == null) return "";
        // Rhino 1.7.15: (1) no ES2019 optional catch `catch{}`, (2) `const` inside loops freezes at iteration 0,
        // (3) Uint8Array.prototype lacks .some()/.every()
        String out = js.replaceAll("catch\\s*\\{", "catch(_e){");
        out = out.replaceAll("\\bconst\\b", "var");
        out = out.replace("access?.resolve", "(access && access.resolve)");
        return RHINO_POLYFILL + out;
    }

    private static String extractGroup(String text, String regex) {
        Matcher m = Pattern.compile(regex).matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private static String extractBacktickConst(String text, String name) {
        Pattern p = Pattern.compile("const\\s+" + name + "\\s*=\\s*`([\\s\\S]*?)`");
        Matcher m = p.matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private static String extractJsFunction(String text, String signature) {
        int start = text.indexOf(signature);
        if (start < 0) return null;
        int braceStart = text.indexOf('{', start);
        if (braceStart < 0) return null;
        int depth = 0;
        boolean inSingle = false, inDouble = false, inTick = false, inLineComment = false;
        for (int i = braceStart; i < text.length(); i++) {
            char c = text.charAt(i);
            char next = (i + 1 < text.length()) ? text.charAt(i + 1) : 0;
            if (inLineComment) {
                if (c == '\n') inLineComment = false;
                continue;
            }
            if (inSingle) {
                if (c == '\\') { i++; continue; }
                if (c == '\'') inSingle = false;
                continue;
            }
            if (inDouble) {
                if (c == '\\') { i++; continue; }
                if (c == '"') inDouble = false;
                continue;
            }
            if (inTick) {
                if (c == '\\') { i++; continue; }
                if (c == '`') inTick = false;
                continue;
            }
            if (c == '/' && next == '/') {
                inLineComment = true;
                i++;
                continue;
            }
            if (c == '\'') { inSingle = true; continue; }
            if (c == '"') { inDouble = true; continue; }
            if (c == '`') { inTick = true; continue; }
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return text.substring(start, i + 1);
                }
            }
        }
        return null;
    }
}
