package io.github.yamichi77.musedroid

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.util.Base64
import com.chaquo.python.Python
import org.json.JSONObject

/**
 * Android's "adb shell content call" only. No network listener, no arbitrary intents.
 * Authorization is checked a second time on the main looper before execution.
 */
class UsbCommands : ContentProvider() {
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (Binder.getCallingUid() != 2000 || method != "invoke") throw SecurityException("ADB shell only")
        val bridge = DeviceBridge.current
        val result = if (bridge == null || bridge.adbUntil <= DeviceBridge.now() || !active())
            obj("ok" to false, "error" to "Enable PC access on the Android device").toString()
        else try {
            require(arg != null && arg.length in 1..32000)
            val request = JSONObject(String(Base64.decode(arg, Base64.URL_SAFE), Charsets.UTF_8))
            val name = request.getString("name")
            val params = request.getJSONObject("arguments")
            Python.getInstance().getModule("androidtv.service")
                .callAttr("invoke",name,params.toString(),true).toString()
        } catch (_: Exception) {
            obj("ok" to false,"error" to "Invalid command or inactive service").toString()
        }
        return Bundle().apply {
            putString("result",Base64.encodeToString(result.toByteArray(),Base64.URL_SAFE or Base64.NO_WRAP))
        }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
