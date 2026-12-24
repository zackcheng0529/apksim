package dev.apksim;

import android.app.Activity;
import android.app.Dialog;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * The photo picker of a run without a window: the device's pictures (MediaStore's images, so what `adb push` put under
 * /sdcard/Pictures is there), newest first, as tiles a test taps. With a window the Mac's file panel picks; headless
 * there is nobody to use one, and a test written for a device looks for the system picker's tiles, each described
 * "Photo taken on DATE", and its privacy note with a Dismiss button. One tap answers the request; Back cancels it.
 */
final class PhotoPicker {
  private static final int COLUMNS = 3;
  private static final int MOST = 60;

  private PhotoPicker() {}

  /** The device's images, newest first: path and time (ms). */
  private static List<File> photos(Activity from) {
    List<File> files = new ArrayList<>();
    String[] columns = {MediaStore.MediaColumns.DATA};
    // (As the system: the picker shows every picture on the device, which is why an app needs no permission for it.)
    try (Cursor c = MediaStoreProvider.asSystem(() -> from.getContentResolver().query(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, columns, null, null,
        MediaStore.MediaColumns.DATE_MODIFIED + " DESC, " + MediaStore.MediaColumns._ID + " DESC"))) {
      while (c != null && c.moveToNext() && files.size() < MOST) {
        String path = c.getString(0);
        if (path != null && new File(path).canRead()) files.add(new File(path));
      }
    } catch (RuntimeException e) {
      System.err.println("[apksim] photo picker: the device's images could not be listed (" + e + ")");
    }
    // Seconds are MediaStore's resolution, and two pushes a moment apart are in one: the file's own time decides.
    files.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
    return files;
  }

  /**
   * Shows the picker over {@code requester}, or returns null when the device has no picture to show. {@code picked}
   * gets the tapped file's path, or null when the picker is cancelled.
   */
  static Dialog show(Activity requester, Consumer<String> picked) {
    if (requester == null || requester.isFinishing() || requester.isDestroyed()) return null;
    List<File> files = photos(requester);
    if (files.isEmpty()) return null;
    Dialog dialog = new Dialog(requester, android.R.style.Theme_Material_Light_NoActionBar);
    float dp = requester.getResources().getDisplayMetrics().density;
    int width = requester.getResources().getDisplayMetrics().widthPixels;
    int gap = Math.round(2 * dp);
    int tile = (width - gap * (COLUMNS + 1)) / COLUMNS;

    LinearLayout page = new LinearLayout(requester);
    page.setOrientation(LinearLayout.VERTICAL);
    page.setBackgroundColor(Color.WHITE);

    TextView title = new TextView(requester);
    title.setText("Photos");
    title.setTextSize(20);
    title.setTextColor(Color.BLACK);
    title.setPadding(Math.round(16 * dp), Math.round(16 * dp), Math.round(16 * dp), Math.round(8 * dp));
    page.addView(title);

    LinearLayout note = new LinearLayout(requester);
    note.setOrientation(LinearLayout.HORIZONTAL);
    note.setGravity(Gravity.CENTER_VERTICAL);
    note.setPadding(Math.round(16 * dp), 0, Math.round(8 * dp), Math.round(8 * dp));
    TextView text = new TextView(requester);
    text.setText("This app can only access the photos you select");
    text.setTextColor(Color.DKGRAY);
    note.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
    Button dismiss = new Button(requester, null, android.R.attr.borderlessButtonStyle);
    dismiss.setText("Dismiss");
    dismiss.setAllCaps(false);
    dismiss.setOnClickListener(v -> note.setVisibility(View.GONE));
    note.addView(dismiss);
    page.addView(note);

    List<Bitmap> shown = new ArrayList<>();
    boolean[] answered = {false};
    LinearLayout rows = new LinearLayout(requester);
    rows.setOrientation(LinearLayout.VERTICAL);
    SimpleDateFormat when = new SimpleDateFormat("MMM d, yyyy, h:mm:ss a", Locale.US);
    LinearLayout row = null;
    for (int i = 0; i < files.size(); i++) {
      File file = files.get(i);
      if (i % COLUMNS == 0) {
        row = new LinearLayout(requester);
        row.setOrientation(LinearLayout.HORIZONTAL);
        rows.addView(row);
      }
      ImageView view = new ImageView(requester);
      view.setScaleType(ImageView.ScaleType.CENTER_CROP);
      view.setBackgroundColor(Color.LTGRAY);
      Bitmap small = small(file, tile);
      if (small != null) {
        shown.add(small);
        view.setImageBitmap(small);
      }
      view.setContentDescription("Photo taken on " + when.format(new Date(file.lastModified())));
      view.setClickable(true);
      view.setOnClickListener(v -> {
        if (answered[0]) return;
        answered[0] = true;
        picked.accept(file.getPath());
        dialog.dismiss();
      });
      LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(tile, tile);
      at.setMargins(gap, gap, 0, 0);
      row.addView(view, at);
    }
    ScrollView scroll = new ScrollView(requester);
    scroll.addView(rows);
    page.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

    dialog.setContentView(page, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    dialog.setOnCancelListener(d -> {
      if (answered[0]) return;
      answered[0] = true;
      picked.accept(null);
    });
    // (Bitmap pixels are native memory, which the collector does not count: they go with the screen.)
    dialog.setOnDismissListener(d -> {
      answered[0] = true;
      for (Bitmap b : shown) b.recycle();
      shown.clear();
    });
    dialog.show();
    return dialog;
  }

  /** The picture scaled down to about a tile's size while decoding; null if it does not decode. */
  private static Bitmap small(File file, int tile) {
    BitmapFactory.Options o = new BitmapFactory.Options();
    o.inJustDecodeBounds = true;
    BitmapFactory.decodeFile(file.getPath(), o);
    if (o.outWidth <= 0 || o.outHeight <= 0) return null;
    int sample = 1;
    while (Math.min(o.outWidth, o.outHeight) / (sample * 2) >= tile) sample *= 2;
    o = new BitmapFactory.Options();
    o.inSampleSize = sample;
    return BitmapFactory.decodeFile(file.getPath(), o);
  }
}
