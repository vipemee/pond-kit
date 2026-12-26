package io.github.vipemee.pond

/** Where the library reports problems. The app plugs its own log in. Never give it names, keys or contents. */
object PondLog {
    @Volatile var sink: (tag: String, message: String) -> Unit = { _, _ -> }
    fun log(tag: String, message: String) = sink(tag, message)
}
