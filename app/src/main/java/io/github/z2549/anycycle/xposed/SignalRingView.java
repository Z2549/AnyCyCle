package io.github.z2549.anycycle.xposed;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Handler;
import android.os.Looper;
import android.telephony.SignalStrength;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;
import android.view.DisplayCutout;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 环形信号指示器（纯 Java 实现，零 kotlin-stdlib 依赖）。
 *
 * 由 MainHook 注入 SystemUI 进程后添加到 WindowManager，在摄像头挖孔处
 * 自绘 1~3 层嵌套进度环：各环紧贴挖孔边缘、由内向外依次堆叠（顺序可配置，
 * 默认 WiFi=最内环、SIM1 次之、SIM2=最外环）。调整任一环粗细时该环向外
 * 扩展（内缘位置不变），永远不会遮挡摄像头。
 *
 * 数据源（本 View 内部注册/注销）：
 *  - WiFi 档位：ConnectivityManager.registerNetworkCallback(TRANSPORT_WIFI)
 *  - SIM 档位：SubscriptionManager 活卡列表 + TelephonyManager.TelephonyCallback
 *
 * 配置来源：MainHook 通过反射调用 applyConfig(String) 推送（volatile 字段）。
 *
 * 该类运行在 SystemUI 进程，任何异常都必须内部消化，不允许抛出。
 * onDraw 整体 try-catch 跳帧；监听器回调内部各自 try-catch。
 */
public class SignalRingView extends View {

    // 显示位掩码（与 AnyCyCleConfig 保持一致：bit0=WIFI、bit1=SIM1、bit2=SIM2）
    private static final int BIT_WIFI = 1;
    private static final int BIT_SIM1 = 2;
    private static final int BIT_SIM2 = 4;

    // 环 ID（嵌套顺序数组里使用）
    private static final int RING_WIFI = 0;
    private static final int RING_SIM1 = 1;
    private static final int RING_SIM2 = 2;

    // 布局模式（与 AnyCyCleConfig.LAYOUT_* 一一对应）
    private static final int LAYOUT_NESTED = 0;
    private static final int LAYOUT_HALF_V = 1;
    private static final int LAYOUT_HALF_H = 2;
    private static final int LAYOUT_HALF_D1 = 3;
    private static final int LAYOUT_HALF_D2 = 4;
    private static final int LAYOUT_TRI = 5;
    private static final int LAYOUT_TRI_I = 6;

    /** 最内环内缘与摄像头挖孔边缘的间隙（dp）：紧贴但不压住相机装饰环 */
    private static final float EDGE_GAP_DP = 1.0f;

    /** 相邻两环之间的间距（dp）：0 = 互相紧贴（用户要求） */
    private static final float RING_GAP_DP = 0f;

    /** 挖孔中心垂直校正（dp）：小米 15 实测系统报告的 cutout 中心比视觉中心高约 0.6dp（张总逐环比对实测） */
    private static final float CUTOUT_Y_CORRECTION_DP = 0.6f;

    // ------------------------------------------------------------------
    // 档位变色规则（不可变，applyConfig 时整体替换）
    // ------------------------------------------------------------------
    private static final class Rule {
        final boolean enabled;
        final int maxLevel;
        final int color;

        Rule(boolean enabled, int maxLevel, int color) {
            this.enabled = enabled;
            this.maxLevel = maxLevel;
            this.color = color;
        }
    }

    private static final class RingConf {
        final float strokeDp;
        final int baseColor;
        final boolean showTrack;
        final Rule[] rules;

        RingConf(float strokeDp, int baseColor, boolean showTrack, Rule[] rules) {
            this.strokeDp = strokeDp;
            this.baseColor = baseColor;
            this.showTrack = showTrack;
            this.rules = rules;
        }
    }

    /** 分段弧的填充方向 */
    private static final int FILL_CW = 0;   // 从弧起点（顺时针端）出发，顺时针推进
    private static final int FILL_CCW = 1;  // 从弧终点（逆时针端）出发，逆时针推进（自下而上）
    private static final int FILL_SYM = 2;  // 从弧两端同时向弧中点对称推进

    /**
     * 绘制层计划：布局引擎把信号源分配到"层/段"上。
     * 一层 = 从挖孔边缘向外堆叠的一个半径位置；层内按段序画 1~3 段弧，
     * 每段绑定一个信号源（半圆组合环 = 2 段、三叉 = 1~3 段、套环 = 每层 1 段整圆）。
     */
    private static final class LayerPlan {
        /** 每段对应的源 id（RING_*），按段序 */
        final int[] ringIds;
        /** 每段弧起点（时钟角：12 点 = 0°，顺时针为正） */
        final float[] starts;
        /** 每段弧长（度）；整圆 = 360 */
        final float[] spans;
        /** 每段填充方向：FILL_* */
        final int[] fills;

        LayerPlan(int[] ringIds, float[] starts, float[] spans, int[] fills) {
            this.ringIds = ringIds;
            this.starts = starts;
            this.spans = spans;
            this.fills = fills;
        }
    }

    // ------------------------------------------------------------------
    // 配置（volatile，由 MainHook 线程推送，onDraw/UI 线程读取）
    // ------------------------------------------------------------------
    private volatile int mask = BIT_WIFI;
    private volatile float cutoutExtraDp = 0f;
    private volatile float offsetXDp = 0f;
    private volatile float offsetYDp = 0f;
    /** 环间分割线：宽度 dp（0=关）与颜色 */
    private volatile float dividerWidthDp = 0f;
    private volatile int dividerColor = 0xFF000000;
    /** 嵌套顺序（内 → 外），元素为 RING_*，必须是三者的完整排列 */
    private volatile int[] ringOrder = new int[]{RING_WIFI, RING_SIM1, RING_SIM2};
    /** 环布局（LAYOUT_* 常量）与布局级旋转/缺口宽度（仅半圆布局用；三叉星辉固定几何） */
    private volatile int layoutMode = LAYOUT_NESTED;
    private volatile float layoutRotDeg = 0f;
    private volatile float layoutGapDeg = 8f;
    private volatile RingConf wifiConf = new RingConf(2.5f, 0xFFFFFFFF, true, new Rule[0]);
    private volatile RingConf sim1Conf = new RingConf(2.5f, 0xFF2196F3, true, new Rule[0]);
    private volatile RingConf sim2Conf = new RingConf(2.5f, 0xFFAB47BC, true, new Rule[0]);

    // ------------------------------------------------------------------
    // 信号状态（volatile，监听器线程写入，UI 线程读取；-1 = 无数据/不绘制）
    // ------------------------------------------------------------------
    private volatile int wifiLevel = -1;
    private volatile int sim1Level = -1;
    private volatile int sim2Level = -1;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final RectF ringRect = new RectF();

    // ------------------------------------------------------------------
    // 数据源句柄（注销用）
    // ------------------------------------------------------------------
    private final ConnectivityManager.NetworkCallback wifiCallback = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities networkCapabilities) {
            try {
                // 档位判重：HyperOS 会周期性推送 capabilities（Portal 扫描间隔数秒一次），
                // 档位没变不重绘，避免小窗区域的无效 invalidate
                int newLevel = normalizeWifiLevel(networkCapabilities);
                if (newLevel != wifiLevel) {
                    wifiLevel = newLevel;
                    postInvalidate();
                }
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void onLost(Network network) {
            try {
                if (wifiLevel != -1) {
                    wifiLevel = -1;
                    postInvalidate();
                }
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void onUnavailable() {
            try {
                if (wifiLevel != -1) {
                    wifiLevel = -1;
                    postInvalidate();
                }
            } catch (Throwable ignored) {
            }
        }
    };

    private boolean wifiRegistered = false;

    private final List<TelephonyManager> simTelephonyManagers = new ArrayList<TelephonyManager>();
    private final List<TelephonyCallback> simCallbacks = new ArrayList<TelephonyCallback>();

    private SubscriptionManager.OnSubscriptionsChangedListener subListener;
    private boolean subListenerRegistered = false;

    /** 指定卡槽（0=SIM1，1=SIM2）的信号档位监听器 */
    private final class SimLevelCallback extends TelephonyCallback
            implements TelephonyCallback.SignalStrengthsListener {

        final int slot;

        SimLevelCallback(int slot) {
            this.slot = slot;
        }

        @Override
        public void onSignalStrengthsChanged(SignalStrength signalStrength) {
            try {
                int lvl = signalStrength == null ? -1 : signalStrength.getLevel();
                setSimLevel(slot, lvl);
            } catch (Throwable ignored) {
            }
        }
    }

    public SignalRingView(Context context) {
        super(context);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
    }

    // ------------------------------------------------------------------
    // 公开接口（MainHook 通过反射调用，签名不可改动）
    // ------------------------------------------------------------------

    /**
     * 推送配置（即时生效）。JSON 格式由 MainHook 生成：
     * <pre>{ "mask":3, "ox":0.0, "oy":0.0, "cutoutExtra":0.0,
     *       "order":["wifi","sim1","sim2"],
     *       "wifi":{"stroke":2.5,"baseColor":-1,"showTrack":true,
     *               "rules":[{"en":true,"max":0,"color":-1}, ...]},
     *       "sim1":{...}, "sim2":{...} }</pre>
     * order 为嵌套顺序（内 → 外），各环自挖孔边缘起向外紧贴堆叠。
     *
     * @return 覆盖当前配置全部启用环所需的外接半径（px，含余量）。
     *         MainHook 据此把悬浮窗收缩为环附近的局部窗口（避免全屏 layer）。
     */
    public float applyConfig(String json) {
        try {
            JSONObject o = new JSONObject(json);
            mask = o.optInt("mask", BIT_WIFI);
            cutoutExtraDp = clamp((float) o.optDouble("cutoutExtra", 0.0), -6f, 6f);
            offsetXDp = (float) o.optDouble("ox", 0.0);
            offsetYDp = (float) o.optDouble("oy", 0.0);
            dividerWidthDp = clamp((float) o.optDouble("divW", 0.0), 0f, 3f);
            dividerColor = o.optInt("divColor", 0xFF000000);
            ringOrder = parseOrder(o.optJSONArray("order"));
            layoutMode = parseLayout(o.optString("layout", "nested"));
            layoutRotDeg = clamp((float) o.optDouble("lrot", 0.0), 0f, 360f);
            layoutGapDeg = clamp((float) o.optDouble("lgap", 8.0), 0f, 30f);
            wifiConf = parseRing(o.optJSONObject("wifi"), 0xFFFFFFFF);
            sim1Conf = parseRing(o.optJSONObject("sim1"), 0xFF2196F3);
            sim2Conf = parseRing(o.optJSONObject("sim2"), 0xFFAB47BC);
        } catch (Throwable ignored) {
            // 配置解析失败保持旧配置，绝不抛出
        }
        postInvalidate();
        return requiredRadiusPx();
    }

    // ------------------------------------------------------------------
    // 配置解析
    // ------------------------------------------------------------------

    private static RingConf parseRing(JSONObject o, int fallbackColor) {
        if (o == null) {
            return new RingConf(2.5f, fallbackColor, true, new Rule[0]);
        }
        float stroke = (float) o.optDouble("stroke", 2.5);
        stroke = clamp(stroke, 1f, 8f);
        int baseColor = o.optInt("baseColor", fallbackColor);
        boolean showTrack = o.optBoolean("showTrack", true);

        Rule[] rules = new Rule[0];
        JSONArray arr = o.optJSONArray("rules");
        if (arr != null) {
            List<Rule> list = new ArrayList<Rule>();
            for (int i = 0; i < arr.length(); i++) {
                try {
                    JSONObject ro = arr.optJSONObject(i);
                    if (ro == null) continue;
                    list.add(new Rule(
                            ro.optBoolean("en", true),
                            ro.optInt("max", 4),
                            ro.optInt("color", baseColor)));
                } catch (Throwable ignored) {
                    // 单条规则损坏跳过
                }
            }
            rules = list.toArray(new Rule[0]);
        }
        return new RingConf(stroke, baseColor, showTrack, rules);
    }

    /** 解析布局 id → LAYOUT_* 常量；非法值回退套环 */
    private static int parseLayout(String s) {
        if ("half_v".equals(s)) return LAYOUT_HALF_V;
        if ("half_h".equals(s)) return LAYOUT_HALF_H;
        if ("half_d1".equals(s)) return LAYOUT_HALF_D1;
        if ("half_d2".equals(s)) return LAYOUT_HALF_D2;
        if ("tri".equals(s)) return LAYOUT_TRI;
        if ("tri_i".equals(s)) return LAYOUT_TRI_I;
        return LAYOUT_NESTED;
    }

    private static float normDeg(float deg) {
        float v = deg % 360f;
        return v < 0f ? v + 360f : v;
    }

    /** 解析嵌套顺序（内 → 外）。必须是 {wifi,sim1,sim2} 的完整排列，非法时回退默认（WiFi 最内）。 */
    private static int[] parseOrder(JSONArray arr) {
        int[] def = new int[]{RING_WIFI, RING_SIM1, RING_SIM2};
        if (arr == null || arr.length() != 3) return def;
        int[] out = new int[3];
        boolean[] used = new boolean[3];
        for (int i = 0; i < 3; i++) {
            String s;
            try {
                s = arr.optString(i);
            } catch (Throwable ignored) {
                return def;
            }
            int id;
            if ("wifi".equals(s)) {
                id = RING_WIFI;
            } else if ("sim1".equals(s)) {
                id = RING_SIM1;
            } else if ("sim2".equals(s)) {
                id = RING_SIM2;
            } else {
                return def;
            }
            if (used[id]) return def;
            out[i] = id;
            used[id] = true;
        }
        return out;
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }

    // ------------------------------------------------------------------
    // 生命周期：注册/注销数据源
    // ------------------------------------------------------------------

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        try {
            registerWifiCallback();
        } catch (Throwable ignored) {
        }
        try {
            registerSubListener();
        } catch (Throwable ignored) {
        }
        try {
            rebindSims();
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        try {
            unregisterWifiCallback();
        } catch (Throwable ignored) {
        }
        try {
            unregisterSims();
        } catch (Throwable ignored) {
        }
        try {
            unregisterSubListener();
        } catch (Throwable ignored) {
        }
        super.onDetachedFromWindow();
    }

    private void registerWifiCallback() {
        if (wifiRegistered) return;
        ConnectivityManager cm =
                (ConnectivityManager) getContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build();
        cm.registerNetworkCallback(request, wifiCallback);
        wifiRegistered = true;
    }

    private void unregisterWifiCallback() {
        if (!wifiRegistered) return;
        ConnectivityManager cm =
                (ConnectivityManager) getContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm != null) {
            cm.unregisterNetworkCallback(wifiCallback);
        }
        wifiRegistered = false;
    }

    private void registerSubListener() {
        if (subListenerRegistered) return;
        SubscriptionManager sm = subscriptionManager();
        if (sm == null) return;
        subListener = new SubscriptionManager.OnSubscriptionsChangedListener() {
            @Override
            public void onSubscriptionsChanged() {
                try {
                    rebindSims();
                } catch (Throwable ignored) {
                }
            }
        };
        sm.addOnSubscriptionsChangedListener(getContext().getMainExecutor(), subListener);
        subListenerRegistered = true;
    }

    private void unregisterSubListener() {
        if (!subListenerRegistered) return;
        SubscriptionManager sm = subscriptionManager();
        if (sm != null && subListener != null) {
            sm.removeOnSubscriptionsChangedListener(subListener);
        }
        subListener = null;
        subListenerRegistered = false;
    }

    /** 按当前活卡列表重新绑定 SIM1/SIM2 的信号监听（卡列表变化时重复调用） */
    @SuppressLint("MissingPermission")
    // 本视图运行在 SystemUI 进程内（宿主已持有 READ_PHONE_STATE）；
    // 且 getActiveSubscriptionInfoList 已捕获 SecurityException 优雅降级。
    private void rebindSims() {
        unregisterSims();

        SubscriptionManager sm = subscriptionManager();
        TelephonyManager tm =
                (TelephonyManager) getContext().getSystemService(Context.TELEPHONY_SERVICE);
        if (sm == null || tm == null) return;

        List<SubscriptionInfo> subs = null;
        try {
            subs = sm.getActiveSubscriptionInfoList();
        } catch (SecurityException se) {
            return; // 无 READ_PHONE_STATE，SIM 环不显示
        } catch (Throwable ignored) {
            return;
        }
        if (subs == null || subs.isEmpty()) return;

        List<SubscriptionInfo> sorted = new ArrayList<SubscriptionInfo>(subs);
        try {
            Collections.sort(sorted, new Comparator<SubscriptionInfo>() {
                @Override
                public int compare(SubscriptionInfo a, SubscriptionInfo b) {
                    return Integer.compare(a.getSimSlotIndex(), b.getSimSlotIndex());
                }
            });
        } catch (Throwable ignored) {
            // 排序失败按原始顺序
        }

        for (int i = 0; i < sorted.size() && i < 2; i++) {
            try {
                SubscriptionInfo info = sorted.get(i);
                TelephonyManager subTm = tm.createForSubscriptionId(info.getSubscriptionId());
                SimLevelCallback cb = new SimLevelCallback(i);
                subTm.registerTelephonyCallback(getContext().getMainExecutor(), cb);
                simTelephonyManagers.add(subTm);
                simCallbacks.add(cb);
                // 立即读一次当前档位，避免等下一次信号变化
                try {
                    SignalStrength ss = subTm.getSignalStrength();
                    if (ss != null) {
                        setSimLevel(i, ss.getLevel());
                    }
                } catch (Throwable ignored) {
                }
            } catch (Throwable ignored) {
                // 单卡绑定失败不影响另一张卡
            }
        }
        postInvalidate();
    }

    private void unregisterSims() {
        for (int i = 0; i < simCallbacks.size(); i++) {
            try {
                TelephonyManager tm = simTelephonyManagers.get(i);
                if (tm != null) {
                    tm.unregisterTelephonyCallback(simCallbacks.get(i));
                }
            } catch (Throwable ignored) {
            }
        }
        simCallbacks.clear();
        simTelephonyManagers.clear();
        sim1Level = -1;
        sim2Level = -1;
    }

    private SubscriptionManager subscriptionManager() {
        try {
            return (SubscriptionManager)
                    getContext().getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void setSimLevel(int slot, int level) {
        int clamped = (level < 0 || level > 4) ? -1 : level;
        // 档位判重：信号强度回调同样高频（含轮询推送），档位没变不重绘
        if (slot == 0) {
            if (sim1Level != clamped) {
                sim1Level = clamped;
                postInvalidate();
            }
        } else if (slot == 1) {
            if (sim2Level != clamped) {
                sim2Level = clamped;
                postInvalidate();
            }
        }
    }

    /**
     * Wi-Fi 档位归一化。getSignalStrength() 对蜂窝网返回 0-4 档，
     * 对 Wi-Fi 返回 RSSI（dBm，负值），此处统一映射为 0-4。
     */
    private int normalizeWifiLevel(NetworkCapabilities nc) {
        if (nc == null) return -1;
        int s;
        try {
            s = nc.getSignalStrength();
        } catch (Throwable ignored) {
            return -1;
        }
        if (s >= 0 && s <= 4) return s;
        if (s <= 0 && s >= -128) { // RSSI dBm（阈值参考 WifiManager.calculateSignalLevel）
            if (s > -55) return 4;
            if (s > -66) return 3;
            if (s > -77) return 2;
            if (s > -88) return 1;
            return 0;
        }
        return -1;
    }

    // ------------------------------------------------------------------
    // 绘制
    // ------------------------------------------------------------------

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        postInvalidate();
    }

    @Override
    protected void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 横竖屏切换后重绘（横屏不绘制）
        postInvalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        try {
            drawRings(canvas);
        } catch (Throwable ignored) {
            // SystemUI 进程内禁止抛出异常，出错跳帧
        }
    }

    private void drawRings(Canvas canvas) {
        // 横屏时不显示
        if (getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE) {
            return;
        }
        if (getWidth() == 0 || getHeight() == 0) return;

        float density = getResources().getDisplayMetrics().density;
        float ox = offsetXDp * density;
        float oy = offsetYDp * density;
        // 自校准：窗口可能被 WMS policy 定位到状态栏上方/下方（lp.y 负偏移后 frame.top<0），
        // 用 getLocationOnScreen 把"屏幕坐标系下挖孔中心"换算回本 View 的绘制坐标系
        int[] loc = new int[2];
        try {
            getLocationOnScreen(loc);
        } catch (Throwable ignored) {
            loc[0] = 0;
            loc[1] = 0;
        }
        // 圆心 = 前置摄像头挖孔中心（屏幕坐标，lsp_CycleBattery 同款定位），
        // 找不到挖孔时回退屏幕顶部中央
        float[] c = cutoutCenter();
        float cx = c[0] + ox - loc[0];
        float cy = c[1] + oy - loc[1];

        // 累进制布局（用户要求）：
        //  - 最内层内缘贴着摄像头挖孔边缘（仅留 EDGE_GAP 微隙，视觉"紧贴"）；
        //  - 后一层内缘贴着前一层外缘（RING_GAP=0，互相紧贴）；
        //  - 调整任意环粗细时圆心不动、该环向外扩展 —— 内缘位置不变，永不遮挡摄像头。
        // 套环布局每层一个源；半圆布局由 planLayers、三叉星辉由 planTriLayers 把多个源分配到同一层
        // 不同段上（多源共环），层间几何不变。
        float cursor = cutoutRadiusPx() + dp(EDGE_GAP_DP);

        int m = mask;
        float divW = dividerWidthDp * density;
        boolean drewAny = false;
        // 三叉星辉：几何随"真正可用的源"数量自适应（3 源三叉 / 2 源左右半圆 / 1 源整圆）；
        // 其余布局按显示开关静态分层，档位缺失的段跳过绘制。
        ArrayList<LayerPlan> layers = isTriLayout(layoutMode)
                ? planTriLayers(activeSourcesForTri(m))
                : planLayers(enabledSources(m), ringOrder);
        for (int li = 0; li < layers.size(); li++) {
            LayerPlan lp = layers.get(li);
            // 本层可见段（level >= 0）；全部无数据则整层跳过
            int visible = 0;
            float stroke = 0f;
            for (int i = 0; i < lp.ringIds.length; i++) {
                if (levelOf(lp.ringIds[i], m) < 0) continue;
                RingConf conf = confOf(lp.ringIds[i]);
                if (conf == null) continue;
                visible++;
                stroke = Math.max(stroke, Math.max(conf.strokeDp * density, 1f));
            }
            if (visible == 0) continue;
            // 层间分割线：在已画层与下一层之间画一圈纯色细环（占据 ringGap 位置）
            if (drewAny && divW > 0.5f) {
                paint.setStrokeWidth(divW);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeCap(Paint.Cap.BUTT);
                paint.setColor(dividerColor);
                float dr = cursor + divW / 2f;
                ringRect.set(cx - dr, cy - dr, cx + dr, cy + dr);
                canvas.drawArc(ringRect, 0f, 360f, false, paint);
                cursor += divW;
            }
            float radius = cursor + stroke / 2f;
            for (int i = 0; i < lp.ringIds.length; i++) {
                int level = levelOf(lp.ringIds[i], m);
                RingConf conf = confOf(lp.ringIds[i]);
                if (conf == null || level < 0) continue;
                drawSeg(canvas, cx, cy, radius, stroke, conf, level,
                        lp.starts[i], lp.spans[i], lp.fills[i]);
            }
            cursor = radius + stroke / 2f + dp(RING_GAP_DP);
            drewAny = true;
        }
    }

    // ------------------------------------------------------------------
    // 布局引擎：把信号源分配到"层/段"（多源共环）
    // ------------------------------------------------------------------

    private static boolean isTriLayout(int layout) {
        return layout == LAYOUT_TRI || layout == LAYOUT_TRI_I;
    }

    /**
     * 生成层计划（第 0 层最内）：
     *  - nested：每个启用源独占一层完整圆，层序 = 嵌套顺序；
     *  - half_*：SIM1+SIM2 组合环（两段 180°，段 0 = 嵌套顺序中靠前的 SIM）
     *            + WiFi 完整圆层（WiFi 在嵌套顺序中排在两张 SIM 之前 → 组合环内侧，否则外侧）；
     *  - tri / tri_i：由 planTriLayers 单独生成（固定几何，不受嵌套顺序/旋转/缺口影响）。
     * 仅 half_* 使用布局旋转与缺口宽度。
     */
    private ArrayList<LayerPlan> planLayers(boolean[] en, int[] order) {
        ArrayList<LayerPlan> out = new ArrayList<LayerPlan>();
        float rot = layoutRotDeg;
        float gap = clamp(layoutGapDeg, 0f, 30f);
        int layout = layoutMode;

        if (layout != LAYOUT_NESTED) {
            // half_*：SIM 组合环两段 180°，段 0 = 嵌套顺序中靠前的 SIM
            float c0, c1; // 段 0 / 段 1 的弧中心角（12 点起顺时针）
            switch (layout) {
                case LAYOUT_HALF_H:
                    c0 = 270f; c1 = 90f; break;   // 左、右
                case LAYOUT_HALF_D1:
                    c0 = 315f; c1 = 135f; break;  // 左上、右下
                case LAYOUT_HALF_D2:
                    c0 = 45f; c1 = 225f; break;   // 右上、左下
                case LAYOUT_HALF_V:
                default:
                    c0 = 0f; c1 = 180f; break;    // 上、下
            }
            int rank1 = orderIndex(order, RING_SIM1);
            int rank2 = orderIndex(order, RING_SIM2);
            int[] comboIds = rank1 < rank2
                    ? new int[]{RING_SIM1, RING_SIM2}
                    : new int[]{RING_SIM2, RING_SIM1};
            float span = 180f - Math.min(gap, 178f);
            float s0 = normDeg(c0 + rot) - span / 2f;
            float s1 = normDeg(c1 + rot) - span / 2f;
            LayerPlan combo = new LayerPlan(
                    comboIds,
                    new float[]{s0, s1},
                    new float[]{span, span},
                    new int[]{FILL_CW, FILL_CW});
            LayerPlan wifi = new LayerPlan(
                    new int[]{RING_WIFI},
                    new float[]{0f},
                    new float[]{360f},
                    new int[]{FILL_CW});

            // WiFi 内外：WiFi 在嵌套顺序中的位次比启用 SIM 的最小位次更靠前 → 内侧
            int rankW = orderIndex(order, RING_WIFI);
            boolean wifiInner;
            if (en[RING_SIM1] && en[RING_SIM2]) {
                wifiInner = rankW < Math.min(rank1, rank2);
            } else if (en[RING_SIM1]) {
                wifiInner = rankW < rank1;
            } else {
                wifiInner = rankW < rank2;
            }
            boolean anySim = en[RING_SIM1] || en[RING_SIM2];
            if (wifiInner) {
                if (en[RING_WIFI]) out.add(wifi);
                if (anySim) out.add(combo);
            } else {
                if (anySim) out.add(combo);
                if (en[RING_WIFI]) out.add(wifi);
            }
            return out;
        }

        // nested：每个启用源独占一层完整圆
        for (int i = 0; i < order.length; i++) {
            if (!en[order[i]]) continue;
            out.add(new LayerPlan(
                    new int[]{order[i]},
                    new float[]{0f},
                    new float[]{360f},
                    new int[]{FILL_CW}));
        }
        return out;
    }

    /**
     * 三叉星辉（固定几何，完全按设计图，不叠加旋转/缺口；嵌套顺序不参与）：
     *
     * 源固定位次：
     *  - WiFi → 正中垂直对称位（正向在下、倒置在上），两端向中间对称填充；
     *  - SIM1 → 左侧位（正向左上 240°→360°、倒置左下 180°→300°），顺时针自下而上填充；
     *  - SIM2 → 右侧位（正向右上 120°→0°、倒置右下 180°→60°），逆时针自下而上填充。
     *
     * 可用源数量决定形态（设计图第二、三行）：
     *  - 3 源：三叉三段各 120°，首尾相接；
     *  - 2 源：整圆按垂直中线分成左右半圆（左 180°→360° 顺时针、右 180°→0° 逆时针），
     *          按 SIM1 > SIM2 > WiFi 优先级，靠前占左半、靠后占右半；
     *  - 1 源：整圆，自正下方（6 点）向左右两侧对称向上填充，到 12 点满格。
     *
     * 角度为时钟角：12 点 = 0°，顺时针为正。
     */
    private ArrayList<LayerPlan> planTriLayers(boolean[] en) {
        ArrayList<LayerPlan> out = new ArrayList<LayerPlan>();
        // 固定优先级：SIM1 > SIM2 > WiFi
        int[] active = new int[3];
        int n = 0;
        if (en[RING_SIM1]) active[n++] = RING_SIM1;
        if (en[RING_SIM2]) active[n++] = RING_SIM2;
        if (en[RING_WIFI]) active[n++] = RING_WIFI;
        if (n == 0) return out;

        LayerPlan plan;
        if (n >= 3) {
            if (layoutMode == LAYOUT_TRI_I) {
                // 倒置：一叉朝下；SIM1 左下、SIM2 右下、WiFi 正上（对称位）
                plan = new LayerPlan(
                        new int[]{RING_SIM2, RING_SIM1, RING_WIFI},
                        new float[]{60f, 180f, 300f},
                        new float[]{120f, 120f, 120f},
                        new int[]{FILL_CCW, FILL_CW, FILL_SYM});
            } else {
                // 正向：一叉朝上；SIM1 左上、SIM2 右上、WiFi 正下（对称位）
                plan = new LayerPlan(
                        new int[]{RING_SIM2, RING_SIM1, RING_WIFI},
                        new float[]{0f, 240f, 120f},
                        new float[]{120f, 120f, 120f},
                        new int[]{FILL_CCW, FILL_CW, FILL_SYM});
            }
        } else if (n == 2) {
            // 双源：左右半圆（正向/倒置一致）；靠前（优先级高）占左半，靠后占右半
            plan = new LayerPlan(
                    new int[]{active[0], active[1]},
                    new float[]{180f, 0f},
                    new float[]{180f, 180f},
                    new int[]{FILL_CW, FILL_CCW});
        } else {
            // 单源：整圆，从正下方向两侧对称填充
            plan = new LayerPlan(
                    new int[]{active[0]},
                    new float[]{180f},
                    new float[]{360f},
                    new int[]{FILL_SYM});
        }
        out.add(plan);
        return out;
    }

    /** 三叉星辉的"真正可用源"：显示开关打开且当前档位有效（>=0）：[wifi, sim1, sim2] */
    private boolean[] activeSourcesForTri(int m) {
        return new boolean[]{
                (m & BIT_WIFI) != 0 && wifiLevel >= 0,
                (m & BIT_SIM1) != 0 && sim1Level >= 0,
                (m & BIT_SIM2) != 0 && sim2Level >= 0,
        };
    }

    /** 源 id 在嵌套顺序中的位次（order 恒为完整排列，必命中） */
    private static int orderIndex(int[] order, int ringId) {
        for (int i = 0; i < order.length; i++) {
            if (order[i] == ringId) return i;
        }
        return 0;
    }

    /** 三源的启用状态（按显示位掩码）：[wifi, sim1, sim2] */
    private boolean[] enabledSources(int m) {
        return new boolean[]{
                (m & BIT_WIFI) != 0,
                (m & BIT_SIM1) != 0,
                (m & BIT_SIM2) != 0,
        };
    }

    private boolean enabledAt(int ringId, int m) {
        switch (ringId) {
            case RING_SIM1:
                return (m & BIT_SIM1) != 0;
            case RING_SIM2:
                return (m & BIT_SIM2) != 0;
            default:
                return (m & BIT_WIFI) != 0;
        }
    }

    private RingConf confOf(int ringId) {
        switch (ringId) {
            case RING_SIM1:
                return sim1Conf;
            case RING_SIM2:
                return sim2Conf;
            default:
                return wifiConf;
        }
    }

    /** 源的当前档位（mask 关 → -1；-1 = 不绘制该段） */
    private int levelOf(int ringId, int m) {
        switch (ringId) {
            case RING_SIM1:
                return (m & BIT_SIM1) != 0 ? sim1Level : -1;
            case RING_SIM2:
                return (m & BIT_SIM2) != 0 ? sim2Level : -1;
            default:
                return (m & BIT_WIFI) != 0 ? wifiLevel : -1;
        }
    }

    /**
     * 画一层的一段弧（每段独立表达自己源的档位）。
     * startDeg = 弧起点（时钟角：12 点 = 0°、顺时针为正），spanDeg = 弧长（整圆 360）。
     * 轨道 = 整段弧（该源颜色 15% alpha）；进度总长 = spanDeg × level / 4，按 fill 方向推进：
     *  - FILL_CW  ：从起点顺时针推进；
     *  - FILL_CCW ：从终点逆时针推进（右侧弧自下而上）；
     *  - FILL_SYM ：从弧两端同时向中点对称推进（每端走进度的一半）。
     */
    private void drawSeg(Canvas canvas, float cx, float cy, float radius, float stroke,
                         RingConf conf, int level, float startDeg, float spanDeg, int fill) {
        if (conf == null || level < 0) return;
        radius = Math.max(radius, stroke / 2f + 1f);

        int color = resolveColor(conf, level);
        ringRect.set(cx - radius, cy - radius, cx + radius, cy + radius);

        paint.setStrokeWidth(stroke);
        paint.setStyle(Paint.Style.STROKE);

        int clamped = Math.max(0, Math.min(level, 4));
        boolean fullCircle = spanDeg >= 359.5f;
        // 时钟角 → Canvas 角：Android drawArc 0° = 3 点钟、顺时针为正，12 点 = -90°
        float startCanvas = startDeg - 90f;

        if (conf.showTrack) {
            int alpha = (int) (Color.alpha(color) * 0.15f) & 0xFF;
            paint.setColor((color & 0x00FFFFFF) | (alpha << 24));
            // 分段弧轨道用平头，避免相邻段圆头在接缝处叠加出深色斑
            paint.setStrokeCap(fullCircle ? Paint.Cap.ROUND : Paint.Cap.BUTT);
            canvas.drawArc(ringRect, startCanvas, spanDeg, false, paint);
        }
        if (clamped <= 0) return;

        paint.setColor(color);
        paint.setStrokeCap(Paint.Cap.ROUND);
        float progress = spanDeg * clamped / 4f;
        if (fill == FILL_CCW) {
            canvas.drawArc(ringRect, startCanvas + spanDeg, -progress, false, paint);
        } else if (fill == FILL_SYM) {
            float half = progress / 2f;
            canvas.drawArc(ringRect, startCanvas, half, false, paint);
            canvas.drawArc(ringRect, startCanvas + spanDeg, -half, false, paint);
        } else {
            canvas.drawArc(ringRect, startCanvas, progress, false, paint);
        }
    }

    /** 取第一条 en 且 level <= max 的规则颜色，无匹配用 baseColor（rules 按 max 升序） */
    private static int resolveColor(RingConf conf, int level) {
        Rule[] rules = conf.rules;
        if (rules != null) {
            for (int i = 0; i < rules.length; i++) {
                Rule r = rules[i];
                if (r != null && r.enabled && level <= r.maxLevel) {
                    return r.color;
                }
            }
        }
        return conf.baseColor;
    }

    // ------------------------------------------------------------------
    // 定位辅助
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // 挖孔锚点：抵御 MIUI 焦点通知（灵动岛）对 DisplayCutout 的动态改写。
    // 实测（小米 15）：焦点通知激活时，窗口收到的 cutout 矩形会被系统临时
    // 改写为包含胶囊的区域（中心 600→468、宽 68→75px），导致环跟着胶囊跑；
    // dumpsys 顶层的物理 cutout 不变。锚点始终记录"最窄且最接近屏幕中心"
    // 的报告，焦点通知消失后自动收敛回真实挖孔。
    // ------------------------------------------------------------------
    private volatile boolean cutoutAnchorReady = false;
    private volatile float cutoutAnchorCx = 0f;
    private volatile float cutoutAnchorCy = 0f;
    private volatile float cutoutAnchorR = 0f;

    /** 尝试把一次挖孔报告设为锚点；仅当报告比现有锚点更可信（更窄 / 更接近屏幕中心且不更宽）时采纳 */
    private boolean adoptCutoutAnchor(float cx, float cy, float r) {
        float screenW = getResources().getDisplayMetrics().widthPixels;
        if (!cutoutAnchorReady) {
            // 首帧合理性检查：居中挖孔机型上，报告中心显著偏离屏幕中心说明
            // 此刻 cutout 已被焦点通知改写（SystemUI 启动瞬间通知可能已激活），
            // 按居中挖孔锚定；非居中挖孔机型可后续用水平偏移滑条补偿。
            if (Math.abs(cx - screenW / 2f) > screenW * 0.10f) {
                cx = screenW / 2f;
            }
            cutoutAnchorCx = cx;
            cutoutAnchorCy = cy;
            cutoutAnchorR = r;
            cutoutAnchorReady = true;
            return true;
        }
        float screenCx = screenW / 2f;
        boolean narrower = r < cutoutAnchorR - 0.5f;
        boolean closerCenter = r <= cutoutAnchorR + 0.5f
                && Math.abs(cx - screenCx) < Math.abs(cutoutAnchorCx - screenCx) - 0.5f;
        if (narrower || closerCenter) {
            cutoutAnchorCx = cx;
            cutoutAnchorCy = cy;
            cutoutAnchorR = r;
            return true;
        }
        return false;
    }

    /**
     * 前置摄像头挖孔中心（屏幕坐标系，借鉴 lsp_CycleBattery 的 CameraRingView 定位）。
     * 取四边中第一个非空的切孔矩形；找不到挖孔时回退屏幕顶部中央。
     * 垂直方向内置 CUTOUT_Y_CORRECTION_DP 校正（小米 15 实测系统报告的矩形中心略偏上）。
     */
    private float[] cutoutCenter() {
        float[] out = new float[2];
        try {
            DisplayCutout cutout = getDisplay() == null ? null : getDisplay().getCutout();
            Rect r = cutoutRect(cutout);
            if (r != null && !r.isEmpty()) {
                float cx = r.exactCenterX();
                float cy = r.exactCenterY();
                float rad = Math.min(r.width(), r.height()) / 2f;
                if (adoptCutoutAnchor(cx, cy, rad)) {
                    out[0] = cx;
                } else {
                    // 当前报告疑似被焦点通知改写，沿用锚点
                    out[0] = cutoutAnchorCx;
                    cy = cutoutAnchorCy;
                }
                out[1] = cy + dp(CUTOUT_Y_CORRECTION_DP);
                return out;
            }
        } catch (Throwable ignored) {
        }
        // 找不到挖孔时回退屏幕顶部中央（屏幕坐标系；注意小窗口下 getWidth() ≠ 屏幕宽）
        out[0] = getResources().getDisplayMetrics().widthPixels / 2f;
        out[1] = statusBarHeightPx() / 2f + dp(CUTOUT_Y_CORRECTION_DP);
        return out;
    }

    /**
     * 摄像头挖孔半径（px）：取切孔矩形宽、高中【较小】者的一半 ——
     * 圆形挖孔时宽=高=孔径；水滴/刘海式挖孔（如小米 15：Rect 68x140）矩形的
     * 长边是刘海深度、短边才是孔径，用 max 会把刘海深度当成半径导致环过大出屏。
     * 锚点就绪后优先用锚点半径（焦点通知激活时报告的矩形会临时变宽）。
     * cutoutExtraDp 为用户微调量（正 = 外扩）。
     */
    private float cutoutRadiusPx() {
        if (cutoutAnchorReady) {
            return Math.max(cutoutAnchorR + cutoutExtraDp * getResources().getDisplayMetrics().density, dp(4f));
        }
        float r = 0f;
        try {
            DisplayCutout cutout = getDisplay() == null ? null : getDisplay().getCutout();
            Rect rect = cutoutRect(cutout);
            if (rect != null && !rect.isEmpty()) {
                r = Math.min(rect.width(), rect.height()) / 2f;
            }
        } catch (Throwable ignored) {
        }
        if (r <= 0f) {
            r = statusBarHeightPx() * 0.32f;
        }
        r += cutoutExtraDp * getResources().getDisplayMetrics().density;
        return Math.max(r, dp(4f));
    }

    /**
     * 覆盖当前配置全部启用源所需的外接半径（px，含 6dp 余量）。
     * 上界口径：假设所有启用源的档位均有效——档位出现/消失时窗口尺寸保持稳定不抖动
     * （drawRings 里 level&lt;0 的段虽然跳过，但占用位置的上界与此一致）。
     * 层数与层内最大粗细由 planLayers / planTriLayers 决定（套环 3 层 / 半圆 2 层 / 三叉 1 层）。
     * MainHook 据此把悬浮窗从全屏收缩为挖孔附近的局部窗口。
     */
    public float requiredRadiusPx() {
        float density = getResources().getDisplayMetrics().density;
        float cursor = cutoutRadiusPx() + dp(EDGE_GAP_DP);
        int m = mask;
        boolean[] en = enabledSources(m);
        // 三叉星辉恒为单层（1/2/3 源都画同一圈），上界按开关启用源计算，
        // 档位有无变化不会改变层数，窗口尺寸稳定。
        ArrayList<LayerPlan> layers = isTriLayout(layoutMode)
                ? planTriLayers(en)
                : planLayers(en, ringOrder);
        float divW = dividerWidthDp * density;
        boolean drewAny = false;
        for (int li = 0; li < layers.size(); li++) {
            LayerPlan lp = layers.get(li);
            // 上界口径：mask 启用即计入（不看 level）——档位出现/消失时窗口尺寸稳定
            float stroke = 0f;
            for (int i = 0; i < lp.ringIds.length; i++) {
                if (!enabledAt(lp.ringIds[i], m)) continue;
                RingConf conf = confOf(lp.ringIds[i]);
                if (conf == null) continue;
                stroke = Math.max(stroke, Math.max(conf.strokeDp * density, 1f));
            }
            if (stroke <= 0f) continue;
            if (drewAny && divW > 0.5f) cursor += divW;
            cursor += stroke;
            drewAny = true;
        }
        return cursor + dp(6f);
    }

    private Rect cutoutRect(DisplayCutout cutout) {
        if (cutout == null) return null;
        Rect r = cutout.getBoundingRectTop();
        if (r != null && !r.isEmpty()) return r;
        r = cutout.getBoundingRectLeft();
        if (r != null && !r.isEmpty()) return r;
        r = cutout.getBoundingRectRight();
        if (r != null && !r.isEmpty()) return r;
        r = cutout.getBoundingRectBottom();
        if (r != null && !r.isEmpty()) return r;
        return null;
    }

    private int statusBarHeightPx() {
        try {
            int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (id > 0) {
                int h = getResources().getDimensionPixelSize(id);
                if (h > 0) return h;
            }
        } catch (Throwable ignored) {
        }
        return (int) dp(24f);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
