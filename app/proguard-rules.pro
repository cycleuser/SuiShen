# llama.cpp / JNI bridge
-keep class com.cycleuser.assistant.llm.LlamaNative { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
