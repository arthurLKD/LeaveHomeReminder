// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.data

import android.content.Context
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

/** 家庭档案：唯一保存的“家”记录（Wi-Fi BSSID + 坐标 + 半径）。 */
data class HomeProfile(
  val bssid: String,
  val latitude: Double,
  val longitude: Double,
  val radiusMeters: Float = 150f,
) {
  /** 不含精确坐标的稳定指纹，用于检测“家变了”而无需泄露位置。 */
  val signature: String
    get() {
      val raw = String.format(
        Locale.US, "%s|%.5f|%.5f|%d", bssid.lowercase(), latitude, longitude, radiusMeters.toInt(),
      )
      return MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        .take(6).joinToString("") { "%02x".format(it) }
    }
}

class HomeProfileStore(context: Context) {
  private val prefs = (context.applicationContext ?: context)
    .getSharedPreferences("leave_home_local", Context.MODE_PRIVATE)

  fun load(): HomeProfile? {
    val raw = prefs.getString(KEY_HOME, null) ?: return null
    return runCatching {
      val item = JSONObject(raw)
      val bssid = item.getString("bssid").lowercase()
      HomeProfile(
        bssid = bssid,
        latitude = item.getDouble("latitude"),
        longitude = item.getDouble("longitude"),
        radiusMeters = item.optDouble("radiusMeters", 150.0).toFloat().coerceIn(50f, 1000f),
      )
    }.getOrNull()
  }

  /** 保存并返回是否改变了已有档案（UI 可据此决定是否调用 reconcile/refresh）。 */
  fun save(profile: HomeProfile): Boolean {
    val sanitized = profile.copy(bssid = profile.bssid.trim().lowercase())
    val changed = load()?.signature != sanitized.signature
    require(WifiSnapshot.normalize(sanitized.bssid) != null && sanitized.latitude.isFinite() &&
      sanitized.longitude.isFinite() && sanitized.latitude in -90.0..90.0 && sanitized.longitude in -180.0..180.0) {
      "家庭网络或位置无效，未保存。"
    }
    check(prefs.edit().putString(
      KEY_HOME,
      JSONObject()
        .put("bssid", sanitized.bssid)
        .put("latitude", sanitized.latitude)
        .put("longitude", sanitized.longitude)
        .put("radiusMeters", sanitized.radiusMeters)
        .toString(),
    ).commit()) { "家庭设置未能保存，请重试。" }
    return changed
  }

  fun clear() {
    prefs.edit().remove(KEY_HOME).commit()
  }

  /** 当前档案指纹（无档案返回 null），用于服务检测 profile 变化。 */
  fun signature(): String? = load()?.signature

  companion object {
    private const val KEY_HOME = "home_profile_v1"

    /** 便捷入口，供 UI 直接调用。 */
    fun create(context: Context): HomeProfileStore = HomeProfileStore(context)
  }
}
