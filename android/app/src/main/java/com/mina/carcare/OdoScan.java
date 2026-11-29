package com.mina.carcare;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.net.Uri;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import androidx.core.content.FileProvider;
import androidx.exifinterface.media.ExifInterface;
import com.google.mlkit.common.MlKitException;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Reads the odometer from a photo, on the phone (ML Kit through Google Play services; the model is downloaded once at install).
 * JS: Android.scanOdo(id, "camera"|"gallery") -> window.onOdoScan({id, ok, img, w, h, lines:[{t, h, x, y, w}], error: cancel|nocam|open|read|model})
 */
public class OdoScan {
    static final int CAMERA = 31, GALLERY = 32;
    private final Activity act;
    private final WebView web;
    private String pendingId;
    private File shot;

    OdoScan(Activity act, WebView web) { this.act = act; this.web = web; }

    @JavascriptInterface
    public void scanOdo(final String id, final String source) {
        act.runOnUiThread(() -> {
            pendingId = id;
            try {
                if ("gallery".equals(source)) {
                    Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("image/*");
                    act.startActivityForResult(Intent.createChooser(i, null), GALLERY);
                } else {
                    File dir = new File(act.getCacheDir(), "odo");
                    dir.mkdirs();
                    shot = new File(dir, "odo.jpg");
                    if (shot.exists()) shot.delete();
                    Uri out = FileProvider.getUriForFile(act, act.getPackageName() + ".files", shot);
                    Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                    i.putExtra(MediaStore.EXTRA_OUTPUT, out);
                    i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    act.startActivityForResult(i, CAMERA);
                }
            } catch (Exception e) {
                fail(id, "nocam");
            }
        });
    }

    /** Returns true when the result belonged to the scanner. */
    boolean onResult(int req, int res, Intent data) {
        if (req != CAMERA && req != GALLERY) return false;
        final String id = pendingId;
        pendingId = null;
        if (res != Activity.RESULT_OK) { send(id, err("cancel")); return true; }
        final Uri uri = req == CAMERA ? Uri.fromFile(shot) : (data != null ? data.getData() : null);
        if (uri == null) { fail(id, "open"); return true; }
        new Thread(() -> read(id, uri)).start();
        return true;
    }

    private void read(String id, Uri uri) {
        try {
            Bitmap bmp = load(uri, 2000);
            if (bmp == null) { fail(id, "open"); return; }
            final JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("w", bmp.getWidth());
            o.put("h", bmp.getHeight());
            o.put("img", thumb(bmp, 720));
            TextRecognizer rec = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
            rec.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener(t -> {
                    try {
                        JSONArray lines = new JSONArray();
                        for (Text.TextBlock b : t.getTextBlocks())
                            for (Text.Line l : b.getLines()) {
                                lines.put(box(l.getText(), l.getBoundingBox(), "l"));
                                for (Text.Element e : l.getElements()) lines.put(box(e.getText(), e.getBoundingBox(), "e"));
                            }
                        o.put("ok", true);
                        o.put("lines", lines);
                    } catch (Exception ex) { try { o.put("ok", false); o.put("error", "read"); } catch (Exception ignored) { } }
                    send(id, o);
                    rec.close();
                })
                .addOnFailureListener(e -> {
                    boolean noModel = e instanceof MlKitException && ((MlKitException) e).getErrorCode() == MlKitException.UNAVAILABLE;
                    fail(id, noModel ? "model" : "read");
                    rec.close();
                });
        } catch (Throwable e) {
            fail(id, "read");
        }
    }

    private static JSONObject box(String text, Rect r, String kind) throws Exception {
        JSONObject j = new JSONObject();
        j.put("t", text);
        j.put("k", kind);
        if (r != null) { j.put("x", r.left); j.put("y", r.top); j.put("w", r.width()); j.put("h", r.height()); }
        return j;
    }

    /** Decodes with downsampling and applies the EXIF rotation, so the text is upright. */
    private Bitmap load(Uri uri, int max) throws Exception {
        BitmapFactory.Options b = new BitmapFactory.Options();
        b.inJustDecodeBounds = true;
        try (InputStream in = act.getContentResolver().openInputStream(uri)) { BitmapFactory.decodeStream(in, null, b); }
        int s = 1;
        while (Math.max(b.outWidth, b.outHeight) / (s * 2) >= max) s *= 2;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = s;
        Bitmap bmp;
        try (InputStream in = act.getContentResolver().openInputStream(uri)) { bmp = BitmapFactory.decodeStream(in, null, o); }
        if (bmp == null) return null;
        int rot = 0;
        try (InputStream in = act.getContentResolver().openInputStream(uri)) {
            int ori = new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            rot = ori == ExifInterface.ORIENTATION_ROTATE_90 ? 90 : ori == ExifInterface.ORIENTATION_ROTATE_180 ? 180 : ori == ExifInterface.ORIENTATION_ROTATE_270 ? 270 : 0;
        } catch (Exception ignored) { }
        float k = Math.min(1f, (float) max / Math.max(bmp.getWidth(), bmp.getHeight()));
        if (rot != 0 || k < 1f) {
            Matrix m = new Matrix();
            m.postScale(k, k);
            m.postRotate(rot);
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
        }
        return bmp;
    }

    private static String thumb(Bitmap bmp, int max) {
        float k = Math.min(1f, (float) max / Math.max(bmp.getWidth(), bmp.getHeight()));
        Bitmap t = k < 1f ? Bitmap.createScaledBitmap(bmp, Math.round(bmp.getWidth() * k), Math.round(bmp.getHeight() * k), true) : bmp;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        t.compress(Bitmap.CompressFormat.JPEG, 72, out);
        return "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
    }

    private JSONObject err(String msg) {
        JSONObject o = new JSONObject();
        try { o.put("ok", false); o.put("error", msg); } catch (Exception ignored) { }
        return o;
    }

    private void fail(String id, String msg) { send(id, err(msg)); }

    private void send(String id, JSONObject o) {
        try { o.put("id", id == null ? "" : id); } catch (Exception ignored) { }
        final String code = "window.onOdoScan&&window.onOdoScan(" + o.toString() + ")";
        act.runOnUiThread(() -> web.evaluateJavascript(code, null));
    }
}
