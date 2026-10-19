# llama.cpp / JNI bridge
-keep class com.cycleuser.suishen.llm.LlamaNative { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
