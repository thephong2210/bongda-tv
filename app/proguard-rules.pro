-keepattributes *Annotation*,Signature
-dontwarn okhttp3.**
-dontwarn okio.**
-keep class com.bongda.tv.model.FootballMatch { *; }
-keep class com.bongda.tv.model.StreamSource { *; }
-keepclassmembers class * implements java.io.Serializable {
    static final long serialVersionUID;
}
