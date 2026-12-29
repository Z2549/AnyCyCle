package io.github.z2549.anycycle.xposed

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * AnyCyCle 配置键、默认值与 JSON 序列化。
 *
 * 同一份代码同时被模块 App（通过 RemotePreferences 写入）与
 * SystemUI 进程内的 Hook（只读 RemotePreferences）使用。
 * 配置通道：libxposed API 102 RemotePreferences（借鉴 lsp_CycleBattery 的做法）。
 */
object AnyCyCleConfig {

    /** RemotePreferences 分组名，两端必须一致 */
    const val PREF_GROUP = "anycycle_settings"

    const val KEY_ENABLED = "enabled"
    const val KEY_HIDE_ICONS = "hide_icons"
    const val KEY_OFFSET_X_DP = "offset_x_dp"
    const val KEY_OFFSET_Y_DP = "offset_y_dp"

    /** 挖孔半径微调（dp）：估算的挖孔半径偏大/偏小时校正，正值 = 向外扩 */
    const val KEY_CUTOUT_EXTRA_DP = "cutout_extra_dp"

    /** 环嵌套顺序（内 → 外），逗号分隔的环 ID：wifi / sim1 / sim2 */
    const val KEY_RING_ORDER = "ring_order"

    /** v1.1 一次性迁移标记：挖孔中心垂直校正内置后，清零历史手动补偿的垂直偏移 */
    const val KEY_MIGRATED_V11 = "migrated_v11_center"

    /** 环间分割线宽度（dp）：0 = 关闭；>0 时在相邻两环之间画一圈分割线 */
    const val KEY_DIVIDER_WIDTH_DP = "divider_width_dp"
    const val DEFAULT_DIVIDER_WIDTH_DP = 0f
    const val DIVIDER_MIN_DP = 0f
    const val DIVIDER_MAX_DP = 3f

    /** 环间分割线颜色（默认黑色） */
    const val KEY_DIVIDER_COLOR = "divider_color"
    const val DEFAULT_DIVIDER_COLOR = 0xFF000000.toInt()

    /** 隐藏桌面图标（禁用 launcher alias，从 LSPosed 管理器仍可打开设置页） */
    const val KEY_HIDE_LAUNCHER = "hide_launcher"
    const val DEFAULT_HIDE_LAUNCHER = false

    /** 显示内容位掩码：bit0=WIFI(1)、bit1=SIM1(2)、bit2=SIM2(4)，可叠加 */
    const val KEY_DISPLAY_MASK = "display_mask"

    /** 每环配置 JSON 键 */
    const val KEY_RING_WIFI = "ring_wifi"
    const val KEY_RING_SIM1 = "ring_sim1"
    const val KEY_RING_SIM2 = "ring_sim2"

    /** 显示位掩码 */
    const val BIT_WIFI = 1
    const val BIT_SIM1 = 2
    const val BIT_SIM2 = 4

    // ------------------------------------------------------------------
    // 默认值
    // ------------------------------------------------------------------

    const val DEFAULT_ENABLED = true

    /** 默认显示 WiFi（用户要求默认 WiFi） */
    const val DEFAULT_DISPLAY_MASK = BIT_WIFI

    /** 启用显示时隐藏状态栏对应原版图标（HyperCeiler 方式） */
    const val DEFAULT_HIDE_ICONS = true

    /** 环 ID（嵌套顺序配置使用） */
    const val RING_WIFI_ID = "wifi"
    const val RING_SIM1_ID = "sim1"
    const val RING_SIM2_ID = "sim2"

    /** 默认嵌套顺序（内 → 外）：最内环 WiFi（用户要求），SIM1、SIM2 依次向外 */
    const val DEFAULT_RING_ORDER = "wifi,sim1,sim2"

    /** 挖孔半径微调默认值与范围（dp） */
    const val DEFAULT_CUTOUT_EXTRA_DP = 0f
    const val CUTOUT_EXTRA_MIN_DP = -6f
    const val CUTOUT_EXTRA_MAX_DP = 6f

    /** 相对默认锚点（状态栏右侧）的偏移（dp） */
    const val DEFAULT_OFFSET_X_DP = 0f
    const val DEFAULT_OFFSET_Y_DP = 0f
    const val OFFSET_MIN_DP = -120f
    const val OFFSET_MAX_DP = 120f

    const val STROKE_MIN_DP = 1f
    const val STROKE_MAX_DP = 8f

    // ------------------------------------------------------------------
    // 环布局（全局，两端一致；SignalRingView 按布局把信号源分配到"层/段"上）
    //
    // 多源共环语义（张总定义）：
    //  - nested 套环：每个信号源独占一层完整圆（经典嵌套，默认）。
    //  - half_* 半圆：一个"组合环"分两段 180°，上半/左上/右上段 = 嵌套顺序中
    //    靠前的 SIM，另一段 = 另一张 SIM；WiFi 按嵌套顺序独立成完整圆环，
    //    套在组合环内侧或外侧 —— 最终两个环，其中一环是两张 SIM 的信号。
    //  - tri / tri_i 三叉星辉（正向 / 倒置）：单环，固定几何、不叠加旋转与缺口、
    //    不使用嵌套顺序。WiFi 占垂直对称位（正向在下、倒置在上，两端向中间对称填充），
    //    SIM1 占左侧（顺时针自下而上），SIM2 占右侧（逆时针自下而上）。
    //    按"真正可用的源"数量自适应：3 源 = 三段 120° 首尾相接；2 源 = 整圆按垂直
    //    中线分左右半圆（按 SIM1 > SIM2 > WiFi 优先级，靠前占左、靠后占右）；
    //    1 源 = 整圆自正下方向两侧对称向上填充。
    // ------------------------------------------------------------------

    /** 套环：三环嵌套（默认，与旧版行为一致） */
    const val LAYOUT_NESTED = "nested"

    /** 上下半圆：组合环上段+下段，缺口在左（9 点）右（3 点）方向 */
    const val LAYOUT_HALF_V = "half_v"

    /** 左右半圆：组合环左段+右段，缺口在上（12 点）下（6 点）方向 */
    const val LAYOUT_HALF_H = "half_h"

    /** 左上右下半圆：组合环左上段+右下段，缺口沿右上-左下对角线 */
    const val LAYOUT_HALF_D1 = "half_d1"

    /** 右上左下半圆：组合环右上段+左下段，缺口沿左上-右下对角线 */
    const val LAYOUT_HALF_D2 = "half_d2"

    /** 三叉星辉 · 正向：一叉朝上（WiFi 正下对称位、SIM1 左上、SIM2 右上） */
    const val LAYOUT_TRI = "tri"

    /** 三叉星辉 · 倒置：一叉朝下（WiFi 正上对称位、SIM1 左下、SIM2 右下） */
    const val LAYOUT_TRI_I = "tri_i"

    /** 全部合法布局 id（App 端选择列表 / Hook 端解析兜底用） */
    val ALL_LAYOUTS = listOf(
        LAYOUT_NESTED, LAYOUT_HALF_V, LAYOUT_HALF_H, LAYOUT_HALF_D1,
        LAYOUT_HALF_D2, LAYOUT_TRI, LAYOUT_TRI_I,
    )

    const val DEFAULT_LAYOUT = LAYOUT_NESTED

    /** RemotePreferences 键：环布局 / 布局旋转 / 缺口宽度 */
    const val KEY_LAYOUT_MODE = "layout_mode"
    const val KEY_LAYOUT_ROTATION_DEG = "layout_rotation_deg"
    const val KEY_LAYOUT_GAP_DEG = "layout_gap_deg"

    /** 布局自由旋转（度，12 点起顺时针，叠加在预设之上；0-360；仅半圆布局使用，三叉星辉固定不旋转） */
    const val DEFAULT_ROTATION_DEG = 0f
    const val ROTATION_MIN_DEG = 0f
    const val ROTATION_MAX_DEG = 360f

    /** 缺口宽度（度）：半圆布局相邻两段之间的空隙（0 = 首尾相接）；三叉星辉按设计图固定无缺口，不使用此值 */
    const val DEFAULT_GAP_DEG = 8f
    const val GAP_MIN_DEG = 0f
    const val GAP_MAX_DEG = 30f

    // ------------------------------------------------------------------
    // 每环配置模型
    // ------------------------------------------------------------------

    /**
     * 档位变色规则：信号档位 [0,4] 落在 (上一条 max, 本条 max] 区间时使用该颜色。
     * 匹配顺序按 maxLevel 升序，取第一条 level <= maxLevel 的启用规则；
     * 无匹配时用 baseColor。
     */
    data class ColorRule(
        val enabled: Boolean = true,
        val maxLevel: Int = 0,
        val color: Int = 0xFFFF3B30.toInt(),
    )

    data class RingCfg(
        val strokeDp: Float = 2.5f,
        val baseColor: Int = 0xFFFFFFFF.toInt(),
        val showTrack: Boolean = true,
        val rules: List<ColorRule> = defaultRulesWifi(),
    )

    /**
     * 默认五档变色：三环同色系但深浅分明（同档位色相一致、明度阶梯化），
     * 多环紧贴时能看出环间差异又不突兀。
     * WiFi = 标准色；SIM1 = 同色相加深；SIM2 = 同色相提亮。阈值 = 档位号本身，用户可逐条改。
     */
    fun defaultRulesWifi(): List<ColorRule> = listOf(
        ColorRule(true, 0, 0xFFD32F2F.toInt()),
        ColorRule(true, 1, 0xFFF57C00.toInt()),
        ColorRule(true, 2, 0xFFFBC02D.toInt()),
        ColorRule(true, 3, 0xFF8BC34A.toInt()),
        ColorRule(true, 4, 0xFF43A047.toInt()),
    )

    fun defaultRulesSim1(): List<ColorRule> = listOf(
        ColorRule(true, 0, 0xFFAD2626.toInt()),
        ColorRule(true, 1, 0xFFC96600.toInt()),
        ColorRule(true, 2, 0xFFCE9D25.toInt()),
        ColorRule(true, 3, 0xFF72A03D.toInt()),
        ColorRule(true, 4, 0xFF37833A.toInt()),
    )

    fun defaultRulesSim2(): List<ColorRule> = listOf(
        ColorRule(true, 0, 0xFFE16363.toInt()),
        ColorRule(true, 1, 0xFFF89D40.toInt()),
        ColorRule(true, 2, 0xFFFCD061.toInt()),
        ColorRule(true, 3, 0xFFA8D278.toInt()),
        ColorRule(true, 4, 0xFF74B475.toInt()),
    )

    /** 兼容旧调用（WiFi 标准色） */
    fun defaultRules(): List<ColorRule> = defaultRulesWifi()

    fun defaultWifi(): RingCfg = RingCfg(baseColor = 0xFFFFFFFF.toInt(), rules = defaultRulesWifi())
    fun defaultSim1(): RingCfg = RingCfg(baseColor = 0xFF2196F3.toInt(), rules = defaultRulesSim1())
    fun defaultSim2(): RingCfg = RingCfg(baseColor = 0xFFAB47BC.toInt(), rules = defaultRulesSim2())

    // ------------------------------------------------------------------
    // JSON 序列化（org.json，Android 平台自带，纯 Java 环境可用）
    // ------------------------------------------------------------------

    fun ringToJson(cfg: RingCfg): String {
        val arr = JSONArray()
        for (r in cfg.rules) {
            arr.put(
                JSONObject()
                    .put("en", r.enabled)
                    .put("max", r.maxLevel)
                    .put("color", r.color)
            )
        }
        return JSONObject()
            .put("stroke", cfg.strokeDp.toDouble())
            .put("baseColor", cfg.baseColor)
            .put("showTrack", cfg.showTrack)
            .put("rules", arr)
            .toString()
    }

    fun ringFromJson(json: String?, fallback: RingCfg): RingCfg {
        if (json.isNullOrEmpty()) return fallback
        return try {
            val o = JSONObject(json)
            val arr = o.optJSONArray("rules")
            val rules = ArrayList<ColorRule>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val ro = arr.optJSONObject(i) ?: continue
                    rules.add(
                        ColorRule(
                            enabled = ro.optBoolean("en", true),
                            maxLevel = ro.optInt("max", 4),
                            color = ro.optInt("color", fallback.baseColor),
                        )
                    )
                }
            }
            RingCfg(
                strokeDp = o.optDouble("stroke", fallback.strokeDp.toDouble()).toFloat(),
                baseColor = o.optInt("baseColor", fallback.baseColor),
                showTrack = o.optBoolean("showTrack", fallback.showTrack),
                rules = rules.ifEmpty { fallback.rules },
            )
        } catch (_: Throwable) {
            fallback
        }
    }

    fun writeRing(prefs: SharedPreferences, key: String, cfg: RingCfg) {
        prefs.edit().putString(key, ringToJson(cfg)).apply()
    }

    /** 在已有 Editor 上写入环配置（批量写场景：恢复默认 / 导入） */
    fun writeRingJson(editor: SharedPreferences.Editor, key: String, cfg: RingCfg) {
        editor.putString(key, ringToJson(cfg))
    }

    // ------------------------------------------------------------------
    // Hook 端整体读取
    // ------------------------------------------------------------------

    /**
     * 解析并纠正嵌套顺序：只保留合法环 ID 并去重，缺失的按默认顺序补到末尾，
     * 保证结果恒为三个环 ID 的排列（内 → 外）。
     */
    fun normalizeRingOrder(raw: String?): List<String> {
        val all = listOf(RING_WIFI_ID, RING_SIM1_ID, RING_SIM2_ID)
        val picked = raw?.split(',')?.map { it.trim() }?.filter { it in all }?.distinct()
            ?: emptyList()
        return picked + all.filter { it !in picked }
    }

    data class Cfg(
        val enabled: Boolean = DEFAULT_ENABLED,
        val displayMask: Int = DEFAULT_DISPLAY_MASK,
        val hideIcons: Boolean = DEFAULT_HIDE_ICONS,
        val cutoutExtraDp: Float = DEFAULT_CUTOUT_EXTRA_DP,
        val ringOrder: List<String> = normalizeRingOrder(DEFAULT_RING_ORDER),
        val layoutMode: String = DEFAULT_LAYOUT,
        val layoutRotationDeg: Float = DEFAULT_ROTATION_DEG,
        val layoutGapDeg: Float = DEFAULT_GAP_DEG,
        val dividerWidthDp: Float = DEFAULT_DIVIDER_WIDTH_DP,
        val dividerColor: Int = DEFAULT_DIVIDER_COLOR,
        val hideLauncher: Boolean = DEFAULT_HIDE_LAUNCHER,
        val offsetXDp: Float = DEFAULT_OFFSET_X_DP,
        val offsetYDp: Float = DEFAULT_OFFSET_Y_DP,
        val wifi: RingCfg = defaultWifi(),
        val sim1: RingCfg = defaultSim1(),
        val sim2: RingCfg = defaultSim2(),
    )

    fun defaults(): Cfg = Cfg()

    fun read(prefs: SharedPreferences): Cfg = Cfg(
        enabled = prefs.getBoolean(KEY_ENABLED, DEFAULT_ENABLED),
        displayMask = prefs.getInt(KEY_DISPLAY_MASK, DEFAULT_DISPLAY_MASK),
        hideIcons = prefs.getBoolean(KEY_HIDE_ICONS, DEFAULT_HIDE_ICONS),
        cutoutExtraDp = prefs.getFloat(KEY_CUTOUT_EXTRA_DP, DEFAULT_CUTOUT_EXTRA_DP),
        ringOrder = normalizeRingOrder(prefs.getString(KEY_RING_ORDER, null)),
        layoutMode = prefs.getString(KEY_LAYOUT_MODE, null)?.takeIf { it in ALL_LAYOUTS }
            ?: DEFAULT_LAYOUT,
        layoutRotationDeg = prefs.getFloat(KEY_LAYOUT_ROTATION_DEG, DEFAULT_ROTATION_DEG),
        layoutGapDeg = prefs.getFloat(KEY_LAYOUT_GAP_DEG, DEFAULT_GAP_DEG),
        dividerWidthDp = prefs.getFloat(KEY_DIVIDER_WIDTH_DP, DEFAULT_DIVIDER_WIDTH_DP),
        dividerColor = prefs.getInt(KEY_DIVIDER_COLOR, DEFAULT_DIVIDER_COLOR),
        hideLauncher = prefs.getBoolean(KEY_HIDE_LAUNCHER, DEFAULT_HIDE_LAUNCHER),
        offsetXDp = prefs.getFloat(KEY_OFFSET_X_DP, DEFAULT_OFFSET_X_DP),
        offsetYDp = prefs.getFloat(KEY_OFFSET_Y_DP, DEFAULT_OFFSET_Y_DP),
        wifi = ringFromJson(prefs.getString(KEY_RING_WIFI, null), defaultWifi()),
        sim1 = ringFromJson(prefs.getString(KEY_RING_SIM1, null), defaultSim1()),
        sim2 = ringFromJson(prefs.getString(KEY_RING_SIM2, null), defaultSim2()),
    )
}
