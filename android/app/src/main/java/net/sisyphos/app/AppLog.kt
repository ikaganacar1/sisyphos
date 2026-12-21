package net.sisyphos.app

import android.util.Log

/**
 * Debug logging that does nothing in release builds: messages may carry endpoint addresses or error text, and
 * message content, keys and payloads are never logged at all.
 */
object AppLog {
    fun d(tag: String, message: String) {
        if (BuildConfig.DEBUG) Log.d(tag, message)
    }
}
