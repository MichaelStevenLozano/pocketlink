# OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**

# Componentes instanciados por nombre desde el manifiesto.
-keep class com.michaellozano.pocketlink.PairingReceiver { *; }
-keep class com.michaellozano.pocketlink.LinkService { *; }
