package com.xlm.aperiolite.data

import android.content.SharedPreferences

// lite 偏好统一代理的实现（2026-12-24 门禁收尾从 Store.kt 抽出）：
// 以前 Ap1*/Freefall/Goal 等各文件自己直连 "lite" 文件，模式/开关类
// 还一律 commit 同步写盘卡调用线程。现在这批文件改走 Store 代理入口
// （companion 里一行委托到这里，调用方 Store.xxx 写法不变；其余存量
// 直连仍在，只许降不许升）。"lite" 文件名只在 Store.liteSp 一处出现，
// 这里只接收已打开的 SharedPreferences，存盘入口不外扩。
// 规矩：读 liteXxx（类型对不上给默认值，不崩，与 Store 实例内
// str/bool/int 同规矩）；模式/开关/草稿类可丢设置走 putXxxAsync
// （apply：内存立刻可见、紧接着读同一键读得到新值，落盘异步，进程
// 被杀可能丢最后一笔，只许用在丢了只是退回旧设置的地方）；密钥/
// 令牌/队列/用户内容库等需要知道真落盘的走 putStringSync/editSync
// （commit 查结果）。多键要么一起改走 editAsync/editSync，不拆成
// 多次单写。静态入口免得只为拨个开关就构造 Store（构造会跑配置
// 迁移检查）。safeFloat/putSafeFloat 是 Store 实例浮点设置的同规矩
// 实现，一并收在这里，Store 传自己的 sp 调用。
internal object StoreLitePrefs {
    fun liteBool(sp: SharedPreferences, key: String, def: Boolean): Boolean =
        runCatching { sp.getBoolean(key, def) }
            .getOrDefault(def)

    fun liteString(sp: SharedPreferences, key: String,
                   def: String?): String? =
        runCatching { sp.getString(key, def) }
            .getOrDefault(def)

    fun liteInt(sp: SharedPreferences, key: String, def: Int): Int =
        runCatching { sp.getInt(key, def) }
            .getOrDefault(def)

    fun liteFloat(sp: SharedPreferences, key: String, def: Float): Float =
        runCatching { sp.getFloat(key, def) }
            .getOrDefault(def)

    fun liteLong(sp: SharedPreferences, key: String, def: Long): Long =
        runCatching { sp.getLong(key, def) }
            .getOrDefault(def)

    /** apply 写开关并回读内存核实；true=已生效待落盘，
     *  不是已落盘保证（见上方规矩）。 */
    fun putBoolAsync(sp: SharedPreferences, key: String,
                     v: Boolean): Boolean = runCatching {
        sp.edit().putBoolean(key, v).apply()
        sp.getBoolean(key, !v) == v
    }.getOrDefault(false)

    fun putStringAsync(sp: SharedPreferences, key: String,
                       v: String): Boolean = runCatching {
        sp.edit().putString(key, v).apply()
        sp.getString(key, null) == v
    }.getOrDefault(false)

    fun putIntAsync(sp: SharedPreferences, key: String,
                    v: Int): Boolean = runCatching {
        sp.edit().putInt(key, v).apply()
        sp.getInt(key, v + 1) == v
    }.getOrDefault(false)

    fun putFloatAsync(sp: SharedPreferences, key: String,
                      v: Float): Boolean = runCatching {
        sp.edit().putFloat(key, v).apply()
        sp.getFloat(key, Float.NaN) == v
    }.getOrDefault(false)

    fun removeAsync(sp: SharedPreferences, key: String): Boolean =
        runCatching {
            sp.edit().remove(key).apply()
            !sp.contains(key)
        }.getOrDefault(false)

    /** 多键一起 apply（内存同批可见）；true=已生效待落盘。 */
    fun editAsync(sp: SharedPreferences,
                  block: (SharedPreferences.Editor) -> Unit): Boolean = runCatching {
        val e = sp.edit()
        block(e)
        e.apply()
        true
    }.getOrDefault(false)

    /** 同步落盘并查结果：密钥/令牌/用户内容库走这个，
     *  不许 apply 假装存上了。 */
    fun putStringSync(sp: SharedPreferences, key: String,
                      v: String): Boolean = runCatching {
        sp.edit().putString(key, v).commit()
    }.getOrDefault(false)

    /** 多键一起 commit 并查结果（强一致多键写）。 */
    fun editSync(sp: SharedPreferences,
                 block: (SharedPreferences.Editor) -> Unit): Boolean = runCatching {
        val e = sp.edit()
        block(e)
        e.commit()
    }.getOrDefault(false)

    // 浮点设置防 NaN/无穷：坏值回默认，免得界面缩放直接崩
    fun safeFloat(sp: SharedPreferences, key: String, def: Float, min: Float, max: Float): Float {
        val v = runCatching { sp.getFloat(key, def) }.getOrDefault(def)
        return if (v.isNaN() || v.isInfinite()) def else v.coerceIn(min, max)
    }
    fun putSafeFloat(sp: SharedPreferences, key: String, v: Float, def: Float,
                             min: Float, max: Float) {
        sp.edit().putFloat(key,
            if (v.isNaN() || v.isInfinite()) def else v.coerceIn(min, max)).apply()
    }
}
