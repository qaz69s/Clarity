# JS 桥：方法名必须保留
-keepclassmembers class com.clarity.app.KsuBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface
