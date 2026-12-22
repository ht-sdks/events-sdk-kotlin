# The instrumentation APK calls only this bridge. Do not keep any SDK classes here.
-keep class com.hightouch.push.minified.Consumer { public *; }

# The separate AndroidJUnitRunner APK references these shared runtime classes by name.
-keep class androidx.tracing.Trace { public *; }
-keep class kotlin.LazyKt** { public *; }
-keep class kotlin.io.CloseableKt { public *; }
-keep class kotlin.jvm.internal.StringCompanionObject { public *; }
