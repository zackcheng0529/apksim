# As expo-modules-core's consumer rules keep the enums its modules return. kotlin-reflect's own rules are added from its jar.
-keep enum * implements dev.apksim.kotlinreflectfixture.Enumerable { *; }
-keep class dev.apksim.kotlinreflectfixture.MainActivity { <init>(); }
-dontwarn org.jetbrains.annotations.**
