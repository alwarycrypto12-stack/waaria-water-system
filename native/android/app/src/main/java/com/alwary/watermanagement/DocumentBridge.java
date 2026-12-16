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
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import android.util.Base64;

public final class DocumentBridge {
    private static final int DOCUMENT_WIDTH = 900;
    private static final int MAX_IMAGE_HEIGHT = 6000;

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
            html = new String(Base64.decode(encodedHtml, Base64.DEFAULT), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException error) {
            showMessage("تعذر تجهيز الوثيقة.");
            return;
        }

        activity.runOnUiThread(() -> {
            WebView webView = new WebView(activity);
            webView.setBackgroundColor(Color.WHITE);
            webView.setClickable(false);
            webView.setFocusable(false);
            webView.setTranslationX(-DOCUMENT_WIDTH);
            activity.addContentView(webView, new FrameLayout.LayoutParams(
                    DOCUMENT_WIDTH, 1200, Gravity.TOP | Gravity.START));
            webView.setWebViewClient(new WebViewClient() {
                @Override
                public void onPageFinished(WebView view, String url) {
                    view.post(() -> {
                        if (print) {
                            printDocument(view, title);
                        } else {
                            shareDocumentImage(view, title);
                        }
                    });
                }
            });
            webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
        });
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

    private void shareDocumentImage(WebView webView, String title) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            showMessage("مشاركة صورة الوثيقة تتطلب Android 10 أو أحدث.");
            removeWebView(webView);
            return;
        }

        int contentHeight = (int) (webView.getContentHeight() * webView.getScale());
        if (contentHeight > MAX_IMAGE_HEIGHT) {
            showMessage("الوثيقة طويلة لمشاركتها كصورة. استخدم الطباعة أو حفظ PDF.");
            removeWebView(webView);
            return;
        }
        int imageHeight = Math.max(1200, contentHeight);
        Bitmap bitmap = Bitmap.createBitmap(DOCUMENT_WIDTH, imageHeight, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(Color.WHITE);
        webView.measure(
                View.MeasureSpec.makeMeasureSpec(DOCUMENT_WIDTH, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(imageHeight, View.MeasureSpec.EXACTLY));
        webView.layout(0, 0, DOCUMENT_WIDTH, imageHeight);
        webView.draw(canvas);

        Uri imageUri = saveImage(bitmap);
        bitmap.recycle();
        removeWebView(webView);
        if (imageUri == null) {
            showMessage("تعذر حفظ صورة الوثيقة لمشاركتها.");
            return;
        }
        launchWhatsAppShare(imageUri, title);
    }

    private Uri saveImage(Bitmap bitmap) {
        String timestamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, "water_document_" + timestamp + ".png");
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/مشروع مياه الوعاريه");
        values.put(MediaStore.Images.Media.IS_PENDING, 1);

        Uri uri = activity.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) {
            return null;
        }
        try (OutputStream output = activity.getContentResolver().openOutputStream(uri)) {
            if (output == null || !bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                activity.getContentResolver().delete(uri, null, null);
                return null;
            }
            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            activity.getContentResolver().update(uri, values, null, null);
            return uri;
        } catch (Exception error) {
            activity.getContentResolver().delete(uri, null, null);
            return null;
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
