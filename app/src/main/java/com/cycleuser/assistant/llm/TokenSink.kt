package com.cycleuser.assistant.llm

/**
 * Receives generated text as it is produced.
 *
 * The only JNI callback in the project on purpose: every extra method on this
 * interface is another thing that can go wrong across the language boundary.
 * Errors come back as exceptions from [LlamaNative.nativeGenerate] instead.
 */
fun interface TokenSink {
    fun onToken(piece: String)
}
