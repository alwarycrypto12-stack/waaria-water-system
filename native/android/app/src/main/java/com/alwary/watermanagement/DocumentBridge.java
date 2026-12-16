package com.alwary.watermanagement;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.ActivityNotFoundException;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.View;
import android.view.ViewGroup;
import android.view.Gravity;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;
import android.print.PrintAttributes;
import android.print.PrintJob;
import android.print.PrintManager;

import java.io.OutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import android.util.Base64;
import org.json.JSONException;
import org.json.JSONObject;

public final class DocumentBridge {
    private static final int DOCUMENT_WIDTH = 900;
    private static final int MAX_IMAGE_HEIGHT = 6000;
    private static final int DOCUMENT_READY_TIMEOUT_MS = 15000;

    private final Activity activity;
    private final Handler handler = new Handler(Looper.getMainLooper());

    DocumentBridge(Activity activity) {
        this.activity = activity;
    }

    @JavascriptInterface
    public void printHtml(String encodedHtml, String title) {
        renderDocument(encodedHtml, title, true);
    }

    @JavascriptInterface
    public void shareImage(String encodedHtml, String title) {
        renderDocument(encodedHtml, title, false);
    }

    private void renderDocument(String encodedHtml, String title, boolean print) {
        final String html;
        try {
            if (encodedHtml == null || encodedHtml.isEmpty()) {
                showMessage("تعذر تجهيز الوثيقة: المحتوى فارغ.");
                return;
            }
            html = new String(Base64.decode(encodedHtml, Base64.DEFAULT), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException error) {
            showMessage("تعذر تجهيز الوثيقة: البيانات غير صالحة.");
            return;
        }

        activity.runOnUiThread(() -> {
            WebView webView = null;
            try {
                webView = new WebView(activity);
                webView.setBackgroundColor(Color.WHITE);
                webView.setClickable(false);
                webView.setFocusable(false);
                webView.setVisibility(View.VISIBLE);
                activity.addContentView(webView, new FrameLayout.LayoutParams(
                        DOCUMENT_WIDTH, 1200, Gravity.TOP | Gravity.START));
                webView.setWebViewClient(new WebViewClient() {
                    @Override
                    public void onPageFinished(WebView view, String url) {
                        if (print) {
                            view.post(() -> printDocument(view, title));
                        } else {
                            waitForDocumentReady(view, title);
                        }
                    }
                });
                webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
            } catch (RuntimeException error) {
                if (webView != null) {
                    removeWebView(webView);
                }
                showMessage("تعذر فتح الوثيقة.");
            }
        });
    }

    private void waitForDocumentReady(WebView webView, String title) {
        String script = "(async function() {" +
                "try {" +
                "const ready = Promise.all([" +
                "(document.fonts ? document.fonts.ready : Promise.resolve())," +
                "Promise.all(Array.from(document.images).map(function(image) {" +
                "return image.decode ? image.decode() : (image.complete && image.naturalWidth > 0 ? Promise.resolve() : new Promise(function(resolve, reject) {" +
                "image.addEventListener('load', resolve, {once:true});" +
                "image.addEventListener('error', function() { reject(new Error('تعذر تحميل صورة داخل الوثيقة')); }, {once:true});" +
                "}));" +
                "}))" +
                "]);" +
                "await Promise.race([ready, new Promise(function(_, reject) { setTimeout(function() { reject(new Error('انتهت مهلة انتظار الخطوط والصور')); }, " +
                DOCUMENT_READY_TIMEOUT_MS + "); })]);" +
                "document.documentElement.style.backgroundColor = '#fff';" +
                "document.body.style.backgroundColor = '#fff';" +
                "Array.from(document.querySelectorAll('.document-actions')).forEach(function(element) { element.style.display = 'none'; });" +
                "await new Promise(function(resolve) { requestAnimationFrame(function() { requestAnimationFrame(resolve); }); });" +
                "return {height: Math.max(document.documentElement.scrollHeight, document.documentElement.offsetHeight, document.body.scrollHeight, document.body.offsetHeight)," +
                "width: Math.max(document.documentElement.scrollWidth, document.body.scrollWidth)};" +
                "} catch (error) { return {error: String(error && error.message ? error.message : error)}; }" +
                "})()";

        try {
            webView.evaluateJavascript(script, result -> {
                if (result == null) {
                    failImageCapture(webView, "تعذر قراءة أبعاد الوثيقة بعد تجهيزها.");
                    return;
                }
                try {
                    JSONObject dimensions = new JSONObject(result);
                    if (dimensions.has("error")) {
                        failImageCapture(webView, "تعذر تجهيز محتوى الصورة: " + dimensions.getString("error"));
                        return;
                    }
                    captureReadyDocument(webView, title, dimensions.getInt("width"), dimensions.getInt("height"));
                } catch (JSONException | RuntimeException error) {
                    failImageCapture(webView, "تعذر تحديد أبعاد صورة الوثيقة.");
                }
            });
        } catch (RuntimeException error) {
            failImageCapture(webView, "تعذر تشغيل محرك إنشاء الصورة.");
        }
    }

    private void captureReadyDocument(WebView webView, String title, int contentWidthCss, int contentHeightCss) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            failImageCapture(webView, "مشاركة صورة الوثيقة تتطلب Android 10 أو أحدث.");
            return;
        }
        float scale = webView.getScale();
        int imageHeight = (int) Math.ceil(contentHeightCss * scale);
        if (contentWidthCss <= 0 || contentHeightCss <= 0
                || Float.isNaN(scale) || Float.isInfinite(scale) || scale <= 0 || imageHeight <= 0) {
            failImageCapture(webView, "أبعاد الوثيقة غير صالحة لإنشاء الصورة.");
            return;
        }
        if (Math.ceil(contentWidthCss * (double) scale) > DOCUMENT_WIDTH) {
            failImageCapture(webView, "محتوى الوثيقة يتجاوز عرض الصورة المحدد.");
            return;
        }
        if (imageHeight > MAX_IMAGE_HEIGHT) {
            failImageCapture(webView, "الوثيقة طويلة لمشاركتها كصورة. استخدم الطباعة أو حفظ PDF.");
            return;
        }

        ViewGroup.LayoutParams currentParams = webView.getLayoutParams();
        if (currentParams instanceof FrameLayout.LayoutParams) {
            currentParams.width = DOCUMENT_WIDTH;
            currentParams.height = imageHeight;
            webView.setLayoutParams(currentParams);
        }
        webView.measure(
                View.MeasureSpec.makeMeasureSpec(DOCUMENT_WIDTH, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(imageHeight, View.MeasureSpec.EXACTLY));
        webView.layout(0, 0, DOCUMENT_WIDTH, imageHeight);
        webView.invalidate();

        webView.postVisualStateCallback(1, new WebView.VisualStateCallback() {
            @Override
            public void onComplete(long requestId) {
                if (webView.getWidth() != DOCUMENT_WIDTH || webView.getHeight() != imageHeight
                        || webView.getVisibility() != View.VISIBLE) {
                    failImageCapture(webView, "تعذر تجهيز مساحة العرض بالحجم المطلوب لالتقاط الوثيقة.");
                    return;
                }
                shareDocumentImage(webView, title, imageHeight);
            }
        });
    }

    private void failImageCapture(WebView webView, String message) {
        removeWebView(webView);
        showMessage(message);
    }

    private void printDocument(WebView webView, String title) {
        PrintManager printManager = (PrintManager) activity.getSystemService(Context.PRINT_SERVICE);
        if (printManager == null) {
            showMessage("خدمة الطباعة غير متاحة على هذا الجهاز.");
            removeWebView(webView);
            return;
        }

        PrintAttributes attributes = new PrintAttributes.Builder()
                .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
                .build();
        try {
            PrintJob job = printManager.print(title, webView.createPrintDocumentAdapter(title), attributes);
            watchPrintJob(job, webView);
        } catch (Exception error) {
            showMessage("تعذر بدء الطباعة على هذا الجهاز.");
            removeWebView(webView);
        }
    }

    private void watchPrintJob(PrintJob job, WebView webView) {
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (job.isCompleted() || job.isCancelled() || job.isFailed()) {
                    removeWebView(webView);
                } else {
                    handler.postDelayed(this, 1000);
                }
            }
        }, 1000);
    }

    private void shareDocumentImage(WebView webView, String title, int imageHeight) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            showMessage("مشاركة صورة الوثيقة تتطلب Android 10 أو أحدث.");
            removeWebView(webView);
            return;
        }

        Bitmap bitmap = null;
        try {
            bitmap = Bitmap.createBitmap(DOCUMENT_WIDTH, imageHeight, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(Color.WHITE);
            webView.draw(canvas);
            if (!containsDocumentContent(bitmap)) {
                throw new IOException("لم يظهر محتوى الوثيقة في الصورة الناتجة.");
            }
            Uri imageUri = saveImage(bitmap);
            removeWebView(webView);
            launchWhatsAppShare(imageUri, title);
        } catch (Exception error) {
            removeWebView(webView);
            showMessage(error.getMessage() == null
                    ? "تعذر إنشاء صورة الوثيقة أو حفظها. أعد المحاولة أو استخدم الطباعة."
                    : error.getMessage());
        } catch (OutOfMemoryError error) {
            removeWebView(webView);
            showMessage("لا توجد ذاكرة كافية لإنشاء صورة الوثيقة. أعد المحاولة أو استخدم الطباعة.");
        } finally {
            if (bitmap != null && !bitmap.isRecycled()) {
                bitmap.recycle();
            }
        }
    }

    private boolean containsDocumentContent(Bitmap bitmap) {
        for (int y = 0; y < bitmap.getHeight(); y += 2) {
            for (int x = 0; x < bitmap.getWidth(); x += 2) {
                int pixel = bitmap.getPixel(x, y);
                if (Color.red(pixel) < 250 || Color.green(pixel) < 250 || Color.blue(pixel) < 250) {
                    return true;
                }
            }
        }
        return false;
    }

    private Uri saveImage(Bitmap bitmap) throws IOException {
        String timestamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, "water_document_" + timestamp + ".png");
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/مشروع مياه الوعاريه");
        values.put(MediaStore.Images.Media.IS_PENDING, 1);

        Uri uri = activity.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) {
            throw new IOException("تعذر إنشاء ملف الصورة.");
        }
        boolean saved = false;
        try {
            try (OutputStream output = activity.getContentResolver().openOutputStream(uri)) {
                if (output == null || !bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                    throw new IOException("تعذر كتابة بيانات الصورة.");
                }
                output.flush();
            }
            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            if (activity.getContentResolver().update(uri, values, null, null) <= 0) {
                throw new IOException("تعذر إكمال حفظ ملف الصورة.");
            }
            try (InputStream input = activity.getContentResolver().openInputStream(uri)) {
                if (input == null || input.read() == -1) {
                    throw new IOException("ملف الصورة الناتج فارغ.");
                }
            }
            saved = true;
            return uri;
        } finally {
            if (!saved) {
                activity.getContentResolver().delete(uri, null, null);
            }
        }
    }

    private void launchWhatsAppShare(Uri imageUri, String title) {
        Intent shareIntent = new Intent(Intent.ACTION_SEND);
        shareIntent.setType("image/png");
        shareIntent.putExtra(Intent.EXTRA_STREAM, imageUri);
        shareIntent.putExtra(Intent.EXTRA_TITLE, title);
        shareIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        shareIntent.setClipData(android.content.ClipData.newRawUri("صورة الوثيقة", imageUri));

        try {
            shareIntent.setPackage("com.whatsapp");
            activity.startActivity(shareIntent);
        } catch (ActivityNotFoundException whatsappUnavailable) {
            try {
                shareIntent.setPackage("com.whatsapp.w4b");
                activity.startActivity(shareIntent);
            } catch (ActivityNotFoundException whatsappBusinessUnavailable) {
                shareIntent.setPackage(null);
                try {
                    activity.startActivity(Intent.createChooser(shareIntent, "مشاركة صورة الوثيقة"));
                } catch (ActivityNotFoundException noShareTarget) {
                    showMessage("لا يوجد تطبيق متاح لمشاركة صورة الوثيقة.");
                }
            }
        } catch (SecurityException error) {
            showMessage("تعذر منح واتساب صلاحية قراءة صورة الوثيقة.");
        }
    }

    private void showMessage(String message) {
        activity.runOnUiThread(() -> Toast.makeText(activity, message, Toast.LENGTH_LONG).show());
    }

    private void removeWebView(WebView webView) {
        handler.post(() -> {
            if (webView.getParent() instanceof ViewGroup) {
                ((ViewGroup) webView.getParent()).removeView(webView);
            }
            webView.destroy();
        });
    }
}
