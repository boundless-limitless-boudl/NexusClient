package site.underskye;

import android.app.Activity;
import android.os.Bundle;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.util.Log;

public final class MainActivity extends Activity {
    private static final String TAG = "Underskye Launcher";

    private WebView webView;
    private UnderskyeBridge nexusBridge;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().setStatusBarColor(0xFF090A0D);
        getWindow().setNavigationBarColor(0xFF090A0D);
        getWindow().getDecorView().setSystemUiVisibility(0);

        webView = new WebView(this);
        webView.setBackgroundColor(0xFF090A0D);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(
                    WebView view,
                    android.webkit.WebResourceRequest request) {
                String url = request.getUrl().toString();
                return !url.startsWith("file:///android_asset/");
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return !url.startsWith("file:///android_asset/");
            }
        });

        nexusBridge = new UnderskyeBridge(this, webView);
        webView.addJavascriptInterface(nexusBridge, "UnderskyeBridge");
        webView.setWebChromeClient(new WebChromeClient());

        setContentView(webView);
        Log.i(TAG, NexusRustBackend.backendInfo());
        Log.i(TAG, "Underskye JVM host available: " + NexusJvmHost.isAvailable());
        Log.i(TAG, "Underskye JVM host status: " + NexusJvmHost.status());
        Log.i(TAG, "Java 21 performance profile (reference only): "
                + NexusRustBackend.recommendedJvmArgs(this, 21));
        webView.loadUrl("file:///android_asset/ui-prototype/index.html");
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
    }

    @Override
    protected void onPause() {
        if (webView != null) webView.onPause();
        super.onPause();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        if (nexusBridge != null) {
            nexusBridge.shutdown();
            nexusBridge = null;
        }
        if (webView != null) {
            webView.removeJavascriptInterface("UnderskyeBridge");
            webView.stopLoading();
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
