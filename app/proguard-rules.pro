# SWIG-generated classes and Android native library bootstrap.
-keep class org.libtorrent4j.swig.** { *; }
-keep class org.libtorrent4j.LibTorrent { *; }
-keepclasseswithmembernames,includedescriptorclasses class org.libtorrent4j.** {
    native <methods>;
}

# Room looks up the generated implementation using the database class name.
-keep class com.btplayer.app.data.db.BTPlayerDatabase { *; }
-keep class com.btplayer.app.data.db.BTPlayerDatabase_Impl { *; }

# Keep serializer metadata and app model serializers for reflective lookup.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault,InnerClasses,EnclosingMethod,Signature
-keep class com.btplayer.app.**$$serializer { *; }
-keepclassmembers class com.btplayer.app.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# The native engine bridges use statically named JNI symbols.
-keepclasseswithmembernames class com.btplayer.app.engine.bt.NativePieceCopy { native <methods>; }
-keepclasseswithmembernames class com.btplayer.app.engine.player.JniMpvBridge { native <methods>; }
