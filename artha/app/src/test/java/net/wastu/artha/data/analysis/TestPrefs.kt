package net.wastu.artha.data.analysis

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.lang.reflect.Proxy

internal class TestPrefs(initial: Map<String, String> = emptyMap()) {
    val values = mutableMapOf<String, String>().apply { putAll(initial) }
    fun getString(key: String, def: String?): String? = values[key] ?: def
    fun putString(key: String, value: String) { values[key] = value }
    private val preferences = proxy<SharedPreferences> { name, args ->
        when (name) {
            "getString" -> values[args[0]] ?: args[1]
            "getInt" -> values[args[0]]?.toIntOrNull() ?: (args[1] as Int)
            "getBoolean" -> values[args[0]]?.toBooleanStrictOrNull() ?: (args[1] as Boolean)
            "contains" -> values.containsKey(args[0])
            "edit" -> editor()
            else -> error("Unexpected preference call: $name")
        }
    }
    val context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = preferences
    }
    private fun editor(): SharedPreferences.Editor {
        val changes = mutableMapOf<String, String?>()
        lateinit var editor: SharedPreferences.Editor
        editor = proxy { name, args ->
            when (name) {
                "putString" -> { changes[args[0] as String] = args[1] as String?; editor }
                "putInt" -> { changes[args[0] as String] = (args[1] as Int).toString(); editor }
                "putBoolean" -> { changes[args[0] as String] = (args[1] as Boolean).toString(); editor }
                "remove" -> { changes[args[0] as String] = null; editor }
                "commit", "apply" -> {
                    for ((key, value) in changes) {
                        if (value == null) values.remove(key) else values[key] = value
                    }
                    true
                }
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
