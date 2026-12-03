package expo.modules.devsettingslauncher

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Executes an ordered list of "open attempts" (JSON produced by src/platform/openers.ts).
 * Shared by the JS module (in-app button) and the widget trampoline activity.
 */
object AttemptRunner {
  private const val TAG = "DevSettingsLauncher"

  /** Only Settings-ish targets may be launched (the trampoline is exported). */
  private val ALLOWED_ACTION_PREFIXES = listOf(
    "android.settings.",
    "com.android.settings.",
    "com.samsung.android.settings.",
    "android.service.quicksettings.action.",
    "android.intent.action.MAIN",
  )
  private val ALLOWED_PACKAGE_PREFIXES = listOf(
    "com.android.settings",
    "com.samsung.android.",
    "com.sec.android.",
    "com.miui.",
    "com.xiaomi.",
    "com.coloros.",
    "com.oplus.",
    "com.oneplus.",
    "com.huawei.",
    "com.google.android.settings",
  )

  /** Row-highlight extras, plus the one fragment extra used to open Software information. */
  private val ALLOWED_STRING_EXTRA_KEYS = setOf(
    ":settings:fragment_args_key",
    ":settings:show_fragment",
  )
  private val ALLOWED_BUNDLE_EXTRA_KEYS = setOf(":settings:show_fragment_args")
  /** Exact fragment classes. A crafted plan cannot point this at an arbitrary Settings page. */
  private val ALLOWED_FRAGMENTS = setOf(
    "com.samsung.android.settings.deviceinfo.softwareinfo.SoftwareInfoSettings",
    "com.samsung.android.settings.deviceinfo.SoftwareInfoSettings",
  )
  private const val SHOW_FRAGMENT = ":settings:show_fragment"
  private const val MAX_EXTRA_VALUE_LEN = 160
  private const val PREFS = "dev_settings_launcher"
  private const val KEY_LAST_ROUTE = "last_route"

  /** Built-in plan used when the widget URI carries none (mirrors android-default in openers.ts). */
  val DEFAULT_PLAN: String = """
    [
      {"kind":"androidIntent","id":"android.devOptions.action","action":"android.settings.APPLICATION_DEVELOPMENT_SETTINGS","requires":"devOptionsEnabled"},
      {"kind":"androidIntent","id":"android.devOptions.dashboardComponent","action":"android.intent.action.MAIN","packageName":"com.android.settings","className":"com.android.settings.Settings${'$'}DevelopmentSettingsDashboardActivity","requires":"devOptionsEnabled"},
      {"kind":"androidIntent","id":"android.deviceInfo","action":"android.settings.DEVICE_INFO_SETTINGS","hint":"Tap Build number 7 times","extras":{"strings":{":settings:fragment_args_key":"build_number"},"bundles":{":settings:show_fragment_args":{":settings:fragment_args_key":"build_number"}}}},
      {"kind":"androidIntent","id":"android.settings","action":"android.settings.SETTINGS"}
    ]
  """.trimIndent()

  /** Settings.Global.DEVELOPMENT_SETTINGS_ENABLED; null if unreadable. */
  fun isDevOptionsEnabled(context: Context): Boolean? = try {
    Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED) != 0
  } catch (e: Settings.SettingNotFoundException) {
    false // never toggled on this device = off
  } catch (e: Throwable) {
    null
  }

  private fun allowedPackage(pkg: String?) = pkg == null || ALLOWED_PACKAGE_PREFIXES.any { pkg.startsWith(it) }

  private fun debug(message: String) {
    if (BuildConfig.DEBUG) Log.d(TAG, message)
  }

  /** JSON `{id, label, at}` of the last attempt that started an activity, or null. */
  fun getLastRoute(context: Context): String? =
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAST_ROUTE, null)

  private fun rememberRoute(context: Context, a: JSONObject) {
    val id = a.optString("id")
    if (id.isEmpty()) return
    val payload = JSONObject()
      .put("id", id)
      .put("label", a.optString("label").ifEmpty { id })
      .put("at", System.currentTimeMillis())
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_LAST_ROUTE, payload.toString())
      .apply()
  }

  private fun conditionHolds(cond: String?, enabled: Boolean?): Boolean = when (cond) {
    null, "" -> true
    "devOptionsEnabled" -> enabled != false
    "devOptionsDisabled" -> enabled != true
    else -> true
  }

  private fun apiOk(a: JSONObject): Boolean {
    val api = Build.VERSION.SDK_INT
    if (a.has("minApi") && api < a.getInt("minApi")) return false
    if (a.has("maxApi") && api > a.getInt("maxApi")) return false
    return true
  }

  /** Build the Intent for one attempt, or null if it is not an allowed Android intent. */
  fun buildIntent(a: JSONObject): Intent? {
    if (a.optString("kind") != "androidIntent") return null
    val action = a.optString("action")
    if (action.isEmpty() || ALLOWED_ACTION_PREFIXES.none { action.startsWith(it) }) return null
    val intent = Intent(action)
    val pkg = a.optString("packageName").ifEmpty { null }
    val cls = a.optString("className").ifEmpty { null }
    if (pkg != null) {
      if (!allowedPackage(pkg)) return null
      if (cls != null) intent.component = ComponentName(pkg, cls) else intent.setPackage(pkg)
    } else if (cls != null) {
      return null
    }
    a.optJSONObject("componentExtra")?.let { ce ->
      val cePkg = ce.optString("packageName")
      if (!allowedPackage(cePkg)) return null
      intent.putExtra(ce.optString("key"), ComponentName(cePkg, ce.optString("className")))
    }
    if (!applyExtras(intent, a)) return null
    return intent
  }

  /** True when this device can start the intent. Missing and non-exported components are skips, not successes. */
  private fun canStart(context: Context, intent: Intent, id: String): Boolean {
    if (intent.component != null) {
      val info = try {
        context.packageManager.getActivityInfo(intent.component!!, 0)
      } catch (e: PackageManager.NameNotFoundException) {
        debug("No activity for $id")
        return false
      } catch (e: Throwable) {
        debug("Cannot inspect $id")
        return false
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !info.exported) {
        debug("Not exported: $id")
        return false
      }
      return true
    }
    val resolved = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
    if (resolved == null) {
      debug("No handler for $id")
      return false
    }
    return true
  }

  private fun putAllowedStrings(target: (String, String) -> Unit, obj: JSONObject) {
    val keys = obj.keys()
    while (keys.hasNext()) {
      val key = keys.next()
      if (key !in ALLOWED_STRING_EXTRA_KEYS) continue
      val value = obj.optString(key)
      if (value.isEmpty() || value.length > MAX_EXTRA_VALUE_LEN) continue
      if (key == SHOW_FRAGMENT && value !in ALLOWED_FRAGMENTS) continue
      target(key, value)
    }
  }

  /**
   * Copy highlight extras and, when requested, the Software information fragment.
   * Returns false when a fragment was requested but could not be copied — launching
   * the host activity without it would open About phone and look like success.
   */
  private fun applyExtras(intent: Intent, a: JSONObject): Boolean {
    val extras = a.optJSONObject("extras") ?: return true
    val strings = extras.optJSONObject("strings")
    val requestedFragment = strings?.optString(SHOW_FRAGMENT)?.takeIf { it.isNotEmpty() }
    if (requestedFragment != null && requestedFragment !in ALLOWED_FRAGMENTS) {
      debug("Refusing ${a.optString("id")}: fragment is not allowed")
      return false
    }
    strings?.let { putAllowedStrings({ key, value -> intent.putExtra(key, value) }, it) }
    if (requestedFragment != null && intent.getStringExtra(SHOW_FRAGMENT) != requestedFragment) {
      debug("Refusing ${a.optString("id")}: fragment extra was not applied")
      return false
    }
    val bundles = extras.optJSONObject("bundles") ?: return true
    val keys = bundles.keys()
    while (keys.hasNext()) {
      val key = keys.next()
      if (key !in ALLOWED_BUNDLE_EXTRA_KEYS) continue
      val inner = bundles.optJSONObject(key) ?: continue
      val bundle = Bundle()
      putAllowedStrings({ innerKey, value -> bundle.putString(innerKey, value) }, inner)
      if (!bundle.isEmpty) intent.putExtra(key, bundle)
    }
    return true
  }

  /** Try one attempt. true = an activity was started. */
  fun tryStart(context: Context, a: JSONObject): Boolean {
    val id = a.optString("id")
    val intent = buildIntent(a) ?: run {
      debug("Blocked $id")
      return false
    }
    if (!canStart(context, intent, id)) return false
    if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
      context.startActivity(intent)
      rememberRoute(context, a)
      debug("Started $id")
      true
    } catch (e: ActivityNotFoundException) {
      debug("No activity for $id")
      false
    } catch (e: SecurityException) {
      debug("Not allowed: $id")
      false
    } catch (e: Throwable) {
      if (BuildConfig.DEBUG) Log.w(TAG, "Failed $id", e)
      false
    }
  }

  /**
   * Run attempts in order, re-checking conditions at launch time.
   * Returns the attempt that opened (JSON), or null if none did.
   */
  fun run(context: Context, planJson: String?): JSONObject? {
    val plan = try {
      JSONArray(if (planJson.isNullOrBlank()) DEFAULT_PLAN else planJson)
    } catch (e: Throwable) {
      JSONArray(DEFAULT_PLAN)
    }
    val enabled = isDevOptionsEnabled(context)
    for (i in 0 until plan.length()) {
      val a = plan.optJSONObject(i) ?: continue
      if (!apiOk(a) || !conditionHolds(a.optString("requires").ifEmpty { null }, enabled)) continue
      if (tryStart(context, a)) return a
    }
    return null
  }
}
