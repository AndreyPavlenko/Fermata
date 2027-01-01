# The Android Auto host links to these by name and signature.
-keep class com.google.android.gms.car.** { *; }
# The host instantiates car activities reflectively.
-keep class * implements com.google.android.gms.car.CarActivityHost$HostedCarActivity { <init>(); }
