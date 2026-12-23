# OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**

# El servicio de accesibilidad se instancia por nombre desde el sistema.
-keep class com.michaellozano.pocketlink.GboardAccessibilityService { *; }
-keep class com.michaellozano.pocketlink.PairingReceiver { *; }
-keep class com.michaellozano.pocketlink.LinkService { *; }
