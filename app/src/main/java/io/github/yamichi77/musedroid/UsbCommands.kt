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
 * DeviceBridge checks authorization again before execution, including on its reader thread.
 */
class UsbCommands : ContentProvider() {
    override fun onCreate() = true

    private fun DeviceBridge.PcGrant.valid() =
        DeviceBridge.current?.pcGrant === this && alive.get() && until > DeviceBridge.now() && active()

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (Binder.getCallingUid() != 2000 || method != "invoke") throw SecurityException("ADB shell only")
        val grant = DeviceBridge.current?.pcGrant
        val result = if (grant == null || !grant.valid())
            obj("ok" to false, "error" to "Enable PC access on the Android device")
        else try {
            require(arg != null && arg.length in 1..32000)
            val request = JSONObject(String(Base64.decode(arg, Base64.URL_SAFE), Charsets.UTF_8))
            if (request.has("pc_grant") && request.opt("pc_grant") != grant.id) {
                obj("ok" to false, "error" to "PC access changed. Queued command rejected before execution.")
            } else {
                val name = request.getString("name")
                val params = request.getJSONObject("arguments")
                val answer = Python.getInstance().getModule("androidtv.service")
                    .callAttr("invoke", name, params.toString(), true, grant.alive).toString()
                if (grant.valid()) JSONObject(answer).put("pc_grant", grant.id)
                else obj("ok" to false, "error" to "PC access ended. Result unconfirmed. Inspect state before retry.")
            }
        } catch (_: Exception) {
            obj("ok" to false, "error" to "Invalid command or inactive service")
        }
        return Bundle().apply {
            putString("result", Base64.encodeToString(result.toString().toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP))
        }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
