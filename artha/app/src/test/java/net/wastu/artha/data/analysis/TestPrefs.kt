package net.wastu.artha.data.analysis

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.lang.reflect.Proxy

/** In-memory SharedPreferences for JVM tests. Only the calls the app makes are implemented. */
internal class TestPrefs(initial: Map<String, Any> = emptyMap()) {
    val values = initial.toMutableMap()
    /** False makes commit() report failure; changes are then dropped unless [updateMemoryOnFailure]. */
    @Volatile var commitSucceeds = true
    var updateMemoryOnFailure = false
    var beforeCommit: (() -> Unit)? = null

    private val preferences = proxy<SharedPreferences> { name, args ->
        when (name) {
            "getString" -> values[args[0]] ?: args[1]
            "getInt" -> values[args[0]]?.toString()?.toIntOrNull() ?: args[1]
            "getLong" -> values[args[0]]?.toString()?.toLongOrNull() ?: args[1]
            "getBoolean" -> values[args[0]]?.toString()?.toBooleanStrictOrNull() ?: args[1]
            "getAll" -> values
            "contains" -> (args[0] as String) in values
            "edit" -> editor()
            else -> error("Unexpected preference call: $name")
        }
    }
    val context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = preferences
    }

    private fun editor(): SharedPreferences.Editor {
        val changes = mutableMapOf<String, Any?>()
        fun save() = changes.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
        lateinit var editor: SharedPreferences.Editor
        editor = proxy { name, args ->
            when (name) {
                "putString", "putInt", "putLong", "putBoolean" -> { changes[args[0] as String] = args[1]; editor }
                "remove" -> { changes[args[0] as String] = null; editor }
                "commit" -> {
                    beforeCommit?.invoke()
                    if (commitSucceeds || updateMemoryOnFailure) save()
                    commitSucceeds
                }
                "apply" -> { save(); null }
                else -> error("Unexpected editor call: $name")
            }
        }
        return editor
    }

    private inline fun <reified T> proxy(crossinline call: (String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            call(method.name, args.orEmpty())
        } as T
}
