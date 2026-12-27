package com.xlm.aperiolite.core

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import java.util.concurrent.ConcurrentHashMap

/**
 * Same-app, non-exported in-memory bridge between the chat process and
 * :browser_general. Sensitive form values never enter command files or Intents.
 * The provider is declared in the browser process so its memory is shared with
 * GeneralBrowserActivity, while ContentResolver.call crosses the process boundary.
 */
class BrowserSecretProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?): Int = 0

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val id = arg?.takeIf { it.matches(Regex("[0-9a-fA-F-]{36}")) }
            ?: return Bundle()
        return when (method) {
            METHOD_PUT -> {
                val value = extras?.getString(KEY_VALUE) ?: return Bundle()
                if (value.length > MAX_VALUE_LENGTH) return Bundle()
                secrets[id] = value
                Bundle().apply { putBoolean(KEY_OK, true) }
            }
            METHOD_TAKE -> {
                val value = secrets.remove(id)
                Bundle().apply {
                    if (value != null) putString(KEY_VALUE, value)
                }
            }
            METHOD_CLEAR -> {
                secrets.remove(id)
                Bundle().apply { putBoolean(KEY_OK, true) }
            }
            else -> Bundle()
        }
    }

    companion object {
        const val AUTHORITY_SUFFIX = ".browsersecrets"
        private const val METHOD_PUT = "put_secret"
        private const val METHOD_TAKE = "take_secret"
        private const val METHOD_CLEAR = "clear_secret"
        private const val KEY_VALUE = "secret_value"
        private const val KEY_OK = "ok"
        private const val MAX_VALUE_LENGTH = 4000
        private val secrets = ConcurrentHashMap<String, String>()

        fun put(context: android.content.Context, id: String, value: String): Boolean =
            runCatching {
                val result = context.contentResolver.call(
                    Uri.parse("content://" + context.packageName + AUTHORITY_SUFFIX),
                    METHOD_PUT, id, Bundle().apply { putString(KEY_VALUE, value) }
                )
                result?.getBoolean(KEY_OK) == true
            }.getOrDefault(false)

        fun take(context: android.content.Context, id: String): String? =
            runCatching {
                context.contentResolver.call(
                    Uri.parse("content://" + context.packageName + AUTHORITY_SUFFIX),
                    METHOD_TAKE, id, null
                )?.getString(KEY_VALUE)
            }.getOrNull()

        fun clear(context: android.content.Context, id: String) {
            runCatching {
                context.contentResolver.call(
                    Uri.parse("content://" + context.packageName + AUTHORITY_SUFFIX),
                    METHOD_CLEAR, id, null
                )
            }
        }
    }
}
