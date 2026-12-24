package dev.apksim;

import android.Manifest;
import android.app.Application;
import android.app.PendingIntent;
import android.app.RecoverableSecurityException;
import android.app.RemoteAction;
import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteQueryBuilder;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Point;
import android.graphics.drawable.Icon;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.StrictMode;
import android.provider.MediaStore;
import android.provider.MediaStore.Audio.AudioColumns;
import android.provider.MediaStore.Files.FileColumns;
import android.provider.MediaStore.MediaColumns;
import android.webkit.MimeTypeMap;
import dev.apksim.video.MediaFacts;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.UserDefinedFileAttributeView;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import org.robolectric.shadows.ShadowContentResolver;
import org.robolectric.shadows.ShadowEnvironment;

/**
 * MediaStore: the content provider "media", over the files of the instance's /sdcard. A device has one in a module of
 * its own (the app sees only android.provider.MediaStore, its client); Robolectric's FakeMediaProvider under the same
 * authority keeps bytes under random names, refuses a video in Downloads and knows nothing of IS_PENDING, sizes or
 * who may see what, so nothing could be published through it. docs/internals/storage-and-device.md has the rules kept
 * here and the ones that are not.
 *
 * <p>The table is a SQLite database: media.db in the slot's device folder for a running instance (a saved picture is
 * still listed at the next launch), in memory for a test, as each test starts with an empty /sdcard. The files are the
 * truth: before every answer the folder is looked over ({@link #sync}), so what the app wrote with java.io.File or adb
 * pushed is listed and what was deleted is not, without the scan a device runs on its own.
 */
public final class MediaStoreProvider extends ContentProvider {
  static final String AUTHORITY = MediaStore.AUTHORITY;

  /** The extended attribute of a file that came from outside the app (adb push, --sdcard-file): not the app's own. */
  private static final String PUSHED = FileAttributes.APKSIMS + "pushed";

  /** A row's size and time when last scanned; null until the file has been seen. */
  private static final String SEEN = "_apksim_seen";

  private static final String TABLE = "files";
  private static final long PENDING_SECONDS = 7 * 24 * 3600, TRASHED_SECONDS = 30 * 24 * 3600;
  private static final int TYPE_PLAYLIST = 4, TYPE_SUBTITLE = 5, TYPE_DOCUMENT = 6;

  private static MediaStoreProvider registered;

  /** What a collection lists, what it takes and where it puts it. */
  private enum Kind {
    IMAGES("images", "image", "image/jpeg", "Pictures", List.of("DCIM", "Pictures"), MediaStore.Images.Media.class),
    AUDIO("audio", "audio", "audio/mpeg", "Music", List.of("Alarms", "Audiobooks", "Music", "Notifications", "Podcasts",
        "Recordings", "Ringtones"), MediaStore.Audio.Media.class),
    VIDEO("video", "video", "video/mp4", "Movies", List.of("DCIM", "Movies", "Pictures"), MediaStore.Video.Media.class),
    DOWNLOADS("downloads", null, null, "Download", List.of("Download"), MediaStore.Downloads.class),
    FILES("file", null, null, "Download", List.of("Download", "Documents"), FileColumns.class);

    final String segment, type, defaultMime, folder;
    final List<String> folders;
    final Class<?> columns;

    Kind(String segment, String type, String defaultMime, String folder, List<String> folders, Class<?> columns) {
      this.segment = segment;
      this.type = type;
      this.defaultMime = defaultMime;
      this.folder = folder;
      this.folders = folders;
      this.columns = columns;
    }

    /** The rows it lists, as SQL; null for all. */
    String rows() {
      return switch (this) {
        case IMAGES -> "media_type=" + FileColumns.MEDIA_TYPE_IMAGE;
        case AUDIO -> "media_type=" + FileColumns.MEDIA_TYPE_AUDIO;
        case VIDEO -> "media_type=" + FileColumns.MEDIA_TYPE_VIDEO;
        case DOWNLOADS -> "is_download=1";
        case FILES -> null;
      };
    }
  }

  /** A Uri taken apart: content://media/VOLUME/images/media/ID and its like. */
  private record Target(String volume, Kind in, long id, boolean known) {
    boolean item() {
      return id >= 0;
    }
  }

  /** A column as android.provider.Column describes it. */
  private record Col(int type, boolean readOnly) {}

  private static Map<String, Col> columns;

  private SQLiteDatabase db;
  private File dbFile;

  /** At each test's setup and before a running instance's Application.onCreate: nothing is opened until it is used. */
  static void install(Application app) {
    MediaStoreProvider p = new MediaStoreProvider();
    ProviderInfo info = new ProviderInfo();
    info.authority = AUTHORITY;
    info.name = MediaStoreProvider.class.getName();
    info.packageName = "com.android.providers.media.module";
    info.exported = true;
    info.grantUriPermissions = true;
    info.applicationInfo = app.getApplicationInfo();
    p.attachInfo(app, info);
    ShadowContentResolver.registerProviderInternal(AUTHORITY, p);
    registered = p;
    // A test's /sdcard/Download is in its /sdcard, as a device's (SlotDevice does it for a running instance):
    // Robolectric has two temp folders, and a file saved by path in the public one would never be listed.
    if (TestActivities.testRun()) {
      ShadowEnvironment.setExternalStoragePublicDirectory(root().toPath());
      SlotDevice.mount(root().toPath(), app);
    }
  }

  /** Before Robolectric's reset. */
  static void reset() {
    MediaStoreProvider p = registered;
    registered = null;
    if (p != null) p.closeDatabase();
  }

  /** Marks [file] as put on the device from outside the app. A file system without attributes keeps none, which is said once. */
  static void markPushed(Path file) {
    Object why = "no user attributes";
    try {
      UserDefinedFileAttributeView v = Files.getFileAttributeView(file, UserDefinedFileAttributeView.class);
      if (v != null) {
        v.write(PUSHED, ByteBuffer.wrap(new byte[] {1}));
        return;
      }
    } catch (IOException | RuntimeException e) {
      why = e;
    }
    try {
      if (!file.toRealPath().startsWith(root().toPath().toRealPath())) return;  // adb push to elsewhere: no matter there
    } catch (IOException e) {
      return;
    }
    if (UNMARKED.getAndSet(true)) return;
    System.err.println("[apksim] a file put on /sdcard cannot be marked as not the app's (" + why
        + "): MediaStore lists it without READ_MEDIA_*, which a device does not");
  }

  private static final AtomicBoolean UNMARKED = new AtomicBoolean();

  private static boolean pushed(Path file) {
    try {
      UserDefinedFileAttributeView v = Files.getFileAttributeView(file, UserDefinedFileAttributeView.class);
      return v != null && v.list().contains(PUSHED);
    } catch (IOException | RuntimeException e) {
      return false;
    }
  }

  /** See PickedFiles: javac does not see the accessor Robolectric adds to framework classes. */
  public Object $$robo$getData() {
    try {
      Field f = ContentProvider.class.getDeclaredField("__robo_data__");
      return f.get(this);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  @Override
  public boolean onCreate() {
    return true;
  }

  // ---- The database

  /** The columns of every collection, from the @Column annotations of their classes. */
  private static synchronized Map<String, Col> columns() {
    if (columns == null) {
      Map<String, Col> all = new LinkedHashMap<>();
      for (Kind c : Kind.values()) all.putAll(columns(c.columns));
      columns = all;
    }
    return columns;
  }

  private static Map<String, Col> columns(Class<?> of) {
    Map<String, Col> all = new LinkedHashMap<>();
    all.put(MediaColumns._ID, new Col(Cursor.FIELD_TYPE_INTEGER, true));  // BaseColumns' has no annotation
    for (Field f : of.getFields()) {
      if (!Modifier.isStatic(f.getModifiers()) || f.getType() != String.class) continue;
      android.provider.Column c = f.getAnnotation(android.provider.Column.class);
      if (c == null) continue;
      try {
        all.put((String) f.get(null), new Col(c.value(), c.readOnly()));
      } catch (IllegalAccessException e) {
        throw new IllegalStateException(e);
      }
    }
    return all;
  }

  private static String affinity(Col c) {
    return switch (c.type) {
      case Cursor.FIELD_TYPE_INTEGER -> "INTEGER";
      case Cursor.FIELD_TYPE_FLOAT -> "REAL";
      case Cursor.FIELD_TYPE_BLOB -> "BLOB";
      default -> "TEXT";
    };
  }

  private SQLiteDatabase db() {
    Path slot = SlotDevice.currentDir();
    File wanted = slot == null ? null : slot.resolve("media.db").toFile();
    if (db != null && db.isOpen() && Objects.equals(wanted, dbFile)) return db;
    closeDatabase();
    dbFile = wanted;
    SQLiteDatabase d = wanted == null ? SQLiteDatabase.create(null) : SQLiteDatabase.openOrCreateDatabase(wanted, null);
    d.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE + " (_id INTEGER PRIMARY KEY AUTOINCREMENT, _data TEXT UNIQUE COLLATE NOCASE, "
        + SEEN + " TEXT)");
    // Columns by what this framework has: a slot an older apksim wrote gets the ones it lacks.
    Set<String> there = new HashSet<>();
    try (Cursor c = d.rawQuery("PRAGMA table_info(" + TABLE + ")", null)) {
      while (c.moveToNext()) there.add(c.getString(1));
    }
    d.beginTransaction();
    try {
      columns().forEach((name, col) -> {
        if (there.contains(name) || name.startsWith("_count")) return;
        String initial = name.equals(MediaColumns.IS_PENDING) || name.equals(MediaColumns.IS_TRASHED)
            || name.equals(MediaColumns.IS_FAVORITE) || name.equals(MediaColumns.IS_DOWNLOAD) || name.equals(MediaColumns.IS_DRM)
            || name.equals(FileColumns.MEDIA_TYPE) ? " DEFAULT 0" : "";
        d.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN \"" + name + "\" " + affinity(col) + initial);
      });
      d.setTransactionSuccessful();
    } finally {
      d.endTransaction();
    }
    return db = d;
  }

  private synchronized void closeDatabase() {
    SQLiteDatabase d = db;
    db = null;
    if (d == null) return;
    try {
      d.close();
    } catch (RuntimeException e) {
      // the reset closes what is left
    }
  }

  private long generation(SQLiteDatabase d) {
    return d.getVersion();
  }

  private long nextGeneration(SQLiteDatabase d) {
    d.setVersion(d.getVersion() + 1);
    return d.getVersion();
  }

  // ---- Who is asking

  private String pkg() {
    return getContext().getPackageName();
  }

  private int target() {
    return getContext().getApplicationInfo().targetSdkVersion;
  }

  private boolean granted(String permission) {
    return getContext().checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
  }

  /** Set while the device itself asks (asSystem), not the app. */
  private static final ThreadLocal<Boolean> SYSTEM = new ThreadLocal<>();

  /**
   * Runs {@code work} as the device's own parts ask the provider: the system's photo picker and adb's shell (`content`)
   * see and remove everybody's media, whatever the app was granted.
   */
  static <T> T asSystem(java.util.function.Supplier<T> work) {
    Boolean before = SYSTEM.get();
    SYSTEM.set(true);
    try {
      return work.get();
    } finally {
      if (before == null) SYSTEM.remove();
      else SYSTEM.set(before);
    }
  }

  private static boolean manager() {
    if (SYSTEM.get() != null) return true;
    try {
      return Environment.isExternalStorageManager();
    } catch (RuntimeException e) {
      return false;  // a test run's external storage has no folder of its own to ask about
    }
  }

  /**
   * The rows the app may read, as SQL: its own, and of others' the kinds it holds the media permission for. Others'
   * pending items are nobody else's business. Null for everything.
   */
  private String readable() {
    if (manager()) return null;
    StringBuilder s = new StringBuilder("(" + own());
    List<Integer> types = new ArrayList<>();
    if (target() >= Build.VERSION_CODES.TIRAMISU) {
      if (granted(Manifest.permission.READ_MEDIA_IMAGES)) types.add(FileColumns.MEDIA_TYPE_IMAGE);
      if (granted(Manifest.permission.READ_MEDIA_VIDEO)) types.add(FileColumns.MEDIA_TYPE_VIDEO);
      if (granted(Manifest.permission.READ_MEDIA_AUDIO)) types.add(FileColumns.MEDIA_TYPE_AUDIO);
    } else if (granted(Manifest.permission.READ_EXTERNAL_STORAGE)) {
      types.addAll(List.of(FileColumns.MEDIA_TYPE_IMAGE, FileColumns.MEDIA_TYPE_VIDEO, FileColumns.MEDIA_TYPE_AUDIO));
    }
    if (!types.isEmpty()) {
      s.append(" OR (is_pending=0 AND media_type IN (");
      for (int i = 0; i < types.size(); i++) s.append(i == 0 ? "" : ",").append(types.get(i));
      s.append("))");
    }
    return s.append(")").toString();
  }

  private String own() {
    return "owner_package_name='" + pkg().replace("'", "''") + "'";
  }

  private String writable() {
    return manager() ? null : own();
  }

  // ---- Uris

  private static Target target(Uri uri) {
    List<String> s = uri.getPathSegments();
    String volume = s.isEmpty() ? "" : s.get(0);
    long id = -1;
    if (s.size() >= 2) {
      Kind in = null;
      int idAt = 2;
      String kind = s.get(1);
      if (kind.equals("downloads")) in = Kind.DOWNLOADS;
      else if (kind.equals("file")) in = Kind.FILES;
      else if (s.size() >= 3 && s.get(2).equals("media")) {
        idAt = 3;
        in = switch (kind) {
          case "images" -> Kind.IMAGES;
          case "audio" -> Kind.AUDIO;
          case "video" -> Kind.VIDEO;
          default -> null;
        };
      }
      if (in != null && s.size() <= idAt + 1) {
        if (s.size() == idAt + 1) {
          try {
            id = Long.parseLong(s.get(idAt));
          } catch (NumberFormatException e) {
            return new Target(volume, in, -1, false);
          }
        }
        return new Target(volume, in, id, true);
      }
    }
    return new Target(volume, null, -1, false);
  }

  private static void checkVolume(Target t) {
    switch (t.volume) {
      case "external", "external_primary", "internal" -> {}
      default -> throw new IllegalArgumentException("Volume " + t.volume + " not found");
    }
  }

  private static Uri uri(String volume, Kind in, long id) {
    Uri.Builder b = new Uri.Builder().scheme(ContentResolver.SCHEME_CONTENT).authority(AUTHORITY).appendPath(volume).appendPath(in.segment);
    if (in.type != null) b.appendPath("media");
    if (id >= 0) b.appendPath(Long.toString(id));
    return b.build();
  }

  // ---- Types

  private static String mimeOf(String name) {
    int dot = name.lastIndexOf('.');
    String type = dot < 0 ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    return type == null ? "application/octet-stream" : type;
  }

  private static int mediaType(String mime) {
    String m = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
    if (m.equals("audio/mpegurl") || m.equals("audio/x-mpegurl") || m.equals("audio/x-scpls") || m.equals("application/x-mpegurl")
        || m.equals("application/vnd.apple.mpegurl") || m.equals("application/vnd.ms-wpl")) return TYPE_PLAYLIST;
    if (m.startsWith("image/")) return FileColumns.MEDIA_TYPE_IMAGE;
    if (m.startsWith("audio/")) return FileColumns.MEDIA_TYPE_AUDIO;
    if (m.startsWith("video/")) return FileColumns.MEDIA_TYPE_VIDEO;
    if (m.equals("application/x-subrip") || m.equals("text/vtt") || m.equals("application/ttml+xml")) return TYPE_SUBTITLE;
    if (m.startsWith("text/") || m.equals("application/pdf") || m.equals("application/rtf") || m.equals("application/epub+zip")
        || m.equals("application/msword") || m.startsWith("application/vnd.ms-") || m.startsWith("application/vnd.openxmlformats-officedocument")
        || m.startsWith("application/vnd.oasis.opendocument")) return TYPE_DOCUMENT;
    return FileColumns.MEDIA_TYPE_NONE;
  }

  @Override
  public String getType(Uri uri) {
    Target t = target(uri);
    if (t.in == null) return null;
    if (!t.item()) {
      return switch (t.in) {
        case IMAGES, AUDIO, VIDEO -> "vnd.android.cursor.dir/" + t.in.type;
        case DOWNLOADS -> MediaStore.Downloads.CONTENT_TYPE;
        case FILES -> null;
      };
    }
    try (Cursor c = query(uri, new String[] {MediaColumns.MIME_TYPE}, (Bundle) null, null)) {
      return c.moveToFirst() ? c.getString(0) : null;
    }
  }

  // ---- Query

  @Override
  public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
    return query(uri, projection, selection, args, sort, null);
  }

  @Override
  public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort, CancellationSignal signal) {
    return query(uri, projection, ContentResolver.createSqlQueryBundle(selection, args, sort), signal);
  }

  @Override
  public Cursor query(Uri uri, String[] projection, Bundle queryArgs, CancellationSignal signal) {
    if (signal != null) signal.throwIfCanceled();
    Bundle args = queryArgs == null ? Bundle.EMPTY : queryArgs;
    Target t = target(uri);
    if (t.in == null) return other(uri, projection, t);
    checkVolume(t);
    StrictMode.ThreadPolicy policy = StrictMode.allowThreadDiskWrites();
    try {
      synchronized (this) {
        SQLiteDatabase d = db();
        sync(d);
        SQLiteQueryBuilder qb = builder(uri, t, args, false);
        List<String> honored = new ArrayList<>();
        String selection = args.getString(ContentResolver.QUERY_ARG_SQL_SELECTION);
        String[] selectionArgs = args.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS);
        String groupBy = args.getString(ContentResolver.QUERY_ARG_SQL_GROUP_BY);
        String[] groupColumns = args.getStringArray(ContentResolver.QUERY_ARG_GROUP_COLUMNS);
        if (groupBy == null && groupColumns != null && groupColumns.length > 0) {
          groupBy = String.join(",", groupColumns);
          honored.add(ContentResolver.QUERY_ARG_GROUP_COLUMNS);
        }
        String having = args.getString(ContentResolver.QUERY_ARG_SQL_HAVING);
        String order = args.getString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER);
        String[] sortColumns = args.getStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS);
        if (order == null && sortColumns != null && sortColumns.length > 0) order = order(args, sortColumns, honored);
        String limit = args.getString(ContentResolver.QUERY_ARG_SQL_LIMIT);
        if (limit == null) limit = uri.getQueryParameter(MediaStore.PARAM_LIMIT);
        if (args.containsKey(ContentResolver.QUERY_ARG_LIMIT) || args.containsKey(ContentResolver.QUERY_ARG_OFFSET)) {
          int offset = args.getInt(ContentResolver.QUERY_ARG_OFFSET, 0);
          limit = args.getInt(ContentResolver.QUERY_ARG_LIMIT, -1) + (offset > 0 ? " OFFSET " + offset : "");
          if (args.containsKey(ContentResolver.QUERY_ARG_LIMIT)) honored.add(ContentResolver.QUERY_ARG_LIMIT);
          if (offset > 0) honored.add(ContentResolver.QUERY_ARG_OFFSET);
        }
        Cursor c = qb.query(d, projection, selection, selectionArgs, groupBy, having, order, limit, signal);
        c.getCount();  // now, under the lock: the next answer may come after a change
        if (!honored.isEmpty()) {
          Bundle extras = new Bundle();
          extras.putStringArray(ContentResolver.EXTRA_HONORED_ARGS, honored.toArray(new String[0]));
          c.setExtras(extras);
        }
        c.setNotificationUri(getContext().getContentResolver(), uri);
        return c;
      }
    } finally {
      StrictMode.setThreadPolicy(policy);
    }
  }

  private static String order(Bundle args, String[] sortColumns, List<String> honored) {
    StringBuilder s = new StringBuilder();
    honored.add(ContentResolver.QUERY_ARG_SORT_COLUMNS);
    String tail = "";
    if (args.containsKey(ContentResolver.QUERY_ARG_SORT_COLLATION)) {
      int collation = args.getInt(ContentResolver.QUERY_ARG_SORT_COLLATION);
      if (collation == java.text.Collator.PRIMARY || collation == java.text.Collator.SECONDARY) tail = " COLLATE NOCASE";
      honored.add(ContentResolver.QUERY_ARG_SORT_COLLATION);
    }
    if (args.containsKey(ContentResolver.QUERY_ARG_SORT_DIRECTION)) {
      boolean down = args.getInt(ContentResolver.QUERY_ARG_SORT_DIRECTION) == ContentResolver.QUERY_SORT_DIRECTION_DESCENDING;
      tail += down ? " DESC" : " ASC";
      honored.add(ContentResolver.QUERY_ARG_SORT_DIRECTION);
    }
    for (String column : sortColumns) s.append(s.length() == 0 ? "" : ", ").append(column).append(tail);
    return s.toString();
  }

  /** The collections nothing here fills (albums, artists, genres, playlists, thumbnails): empty, as before a scan. */
  private static Cursor other(Uri uri, String[] projection, Target t) {
    List<String> s = uri.getPathSegments();
    boolean known = s.size() >= 3 && (s.get(1).equals("audio") || s.get(1).equals("images") || s.get(1).equals("video"));
    if (!known) throw new IllegalArgumentException("Unknown URL " + uri);
    checkVolume(t);
    return new MatrixCursor(projection == null ? new String[] {"_id"} : projection);
  }

  /** The builder for [t]: its rows among those the app may read (or write), with pending and trashed ones as asked. */
  private SQLiteQueryBuilder builder(Uri uri, Target t, Bundle args, boolean write) {
    SQLiteQueryBuilder qb = new SQLiteQueryBuilder();
    qb.setTables(TABLE);
    qb.setStrict(true);
    qb.setStrictColumns(true);
    // Functions and LIMIT smuggled into a selection or sort order: refused from a targetSdk of 30.
    qb.setStrictGrammar(target() >= Build.VERSION_CODES.R);
    HashMap<String, String> map = new HashMap<>();
    for (String c : columns(t.in.columns).keySet()) map.put(c, c);
    map.put("_count", "COUNT(*) AS _count");
    qb.setProjectionMap(map);
    for (String w : where(uri, t, args, write)) {
      qb.appendWhereStandalone(w);
    }
    return qb;
  }

  private List<String> where(Uri uri, Target t, Bundle args, boolean write) {
    List<String> w = new ArrayList<>();
    if (t.item()) w.add("_id=" + t.id);
    if (t.in.rows() != null) w.add(t.in.rows());
    if (t.volume.equals(MediaStore.VOLUME_INTERNAL)) w.add("0");  // the system's own sounds: none here
    String allowed = write ? writable() : readable();
    if (allowed != null) w.add(allowed);
    int pending = args.getInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_DEFAULT);
    if (uri.getBooleanQueryParameter(MediaStore.PARAM_INCLUDE_PENDING, false)) pending = MediaStore.MATCH_INCLUDE;
    match(w, MediaColumns.IS_PENDING, pending, t.item());
    match(w, MediaColumns.IS_TRASHED, args.getInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_DEFAULT), t.item());
    int favorite = args.getInt(MediaStore.QUERY_ARG_MATCH_FAVORITE, MediaStore.MATCH_DEFAULT);
    if (favorite != MediaStore.MATCH_DEFAULT) match(w, MediaColumns.IS_FAVORITE, favorite, t.item());
    return w;
  }

  private static void match(List<String> where, String column, int how, boolean item) {
    int h = how != MediaStore.MATCH_DEFAULT ? how : item ? MediaStore.MATCH_INCLUDE : MediaStore.MATCH_EXCLUDE;
    if (h == MediaStore.MATCH_EXCLUDE) where.add(column + "=0");
    else if (h == MediaStore.MATCH_ONLY) where.add(column + "=1");
  }

  // ---- Where a file goes

  private static File root() {
    return Environment.getExternalStorageDirectory();
  }

  private static boolean flag(ContentValues v, String key) {
    Object o = v.get(key);
    if (o instanceof Boolean b) return b;
    Integer i = v.getAsInteger(key);
    return i != null && i != 0;
  }

  /** RELATIVE_PATH as it is kept: no leading slash, one trailing, no folder a file system refuses. */
  private static String relativePath(String path) {
    StringBuilder s = new StringBuilder();
    for (String part : path.split("/")) {
      if (part.isEmpty() || part.equals(".") || part.equals("..")) continue;
      s.append(android.os.FileUtils.buildValidFatFilename(part)).append('/');
    }
    return s.length() == 0 ? "/" : s.toString();
  }

  /** DATA (or File.getPath) as RELATIVE_PATH and DISPLAY_NAME; null outside /sdcard. */
  private static String[] apart(String data) {
    String root = root().getPath();
    String real = root;
    try {
      real = root().getCanonicalPath();  // MediaScannerConnection passes canonical paths; a Mac's temp folder is a link
    } catch (IOException e) {
      // then only as named
    }
    for (String r : List.of(root, real, "/sdcard", "/storage/emulated/0", "/mnt/sdcard")) {
      if (!data.startsWith(r + "/")) continue;
      String rest = data.substring(r.length() + 1);
      int slash = rest.lastIndexOf('/');
      return new String[] {slash < 0 ? "/" : rest.substring(0, slash + 1), rest.substring(slash + 1)};
    }
    return null;
  }

  /** The folder of a RELATIVE_PATH: the one there is, whatever its case, as shared storage has no "download" beside "Download". */
  private static File folder(String relative) {
    File dir = root();
    for (String part : relative.split("/")) {
      if (!part.isEmpty()) dir = child(dir, part);
    }
    return dir;
  }

  private static File child(File dir, String name) {
    File exact = new File(dir, name);
    String[] there = dir.list();
    if (there == null) return exact;
    String other = null;
    for (String s : there) {
      if (s.equals(name)) return exact;
      if (s.equalsIgnoreCase(name) && (other == null || s.compareTo(other) < 0)) other = s;
    }
    return other == null ? exact : new File(dir, other);
  }

  /** A path as the table compares it (NOCASE: A-Z only). A Linux host's file system tells the two cases apart; a device's does not. */
  private static String key(String path) {
    char[] c = path.toCharArray();
    for (int i = 0; i < c.length; i++) if (c[i] >= 'A' && c[i] <= 'Z') c[i] += 'a' - 'A';
    return new String(c);
  }

  /** A folder of [allowed], whatever its case, or IllegalArgumentException as MediaProvider words it. */
  private static void checkFolder(Uri uri, String relative, Collection<String> allowed) {
    String primary = relative.equals("/") ? null : relative.substring(0, relative.indexOf('/'));
    for (String a : allowed) if (a.equalsIgnoreCase(primary)) return;
    throw new IllegalArgumentException("Primary directory " + primary + " not allowed for " + uri + "; allowed directories are " + allowed);
  }

  private static Collection<String> allowed(Kind in, String mime) {
    if (in != Kind.FILES) return in.folders;
    Set<String> all = new LinkedHashSet<>(in.folders);
    for (Kind c : Kind.values()) {
      if (c.type != null && mime != null && mime.startsWith(c.type + "/")) all.addAll(c.folders);
    }
    return all;
  }

  /** The name in [dir] nobody has in any case ([own] aside): "name.ext", "name (1).ext" ... as a device numbers them (a DCIM picture's too). */
  private static String unique(File dir, String mime, String displayName, String own) throws FileNotFoundException {
    String[] parts = android.os.FileUtils.splitFileName(mime, displayName);
    String ext = parts[1] == null || parts[1].isEmpty() ? "" : "." + parts[1];
    Set<String> taken = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    String[] there = dir.list();
    if (there != null) taken.addAll(List.of(there));
    if (own != null && dir.equals(new File(own).getParentFile())) taken.remove(new File(own).getName());
    for (int i = 0; i < 32; i++) {
      String name = parts[0] + (i == 0 ? "" : " (" + i + ")") + ext;
      if (!taken.contains(name)) return name;
    }
    throw new FileNotFoundException("Failed to create unique file");
  }

  /** The name on disk: a pending or trashed file hides behind a dot, with the second it is cleared away. */
  private static String onDisk(String name, boolean pending, boolean trashed, Long expires) {
    if (trashed) return ".trashed-" + expires + "-" + name;
    if (pending) return ".pending-" + expires + "-" + name;
    return name;
  }

  private static void put(ContentValues v, File file, String relative, String name) {
    v.put(MediaColumns.DATA, file.getPath());
    v.put(MediaColumns.RELATIVE_PATH, relative);
    v.put(MediaColumns.DISPLAY_NAME, name);
    v.put(MediaColumns.VOLUME_NAME, MediaStore.VOLUME_EXTERNAL_PRIMARY);
    v.put(MediaColumns.IS_DOWNLOAD, relative.toLowerCase(Locale.ROOT).startsWith("download/") ? 1 : 0);
    String parent = file.getParent();
    boolean top = relative.equals("/");
    v.put(MediaColumns.BUCKET_ID, parent.toLowerCase(Locale.ROOT).hashCode());
    v.put(MediaColumns.BUCKET_DISPLAY_NAME, top ? null : new File(parent).getName());
    int dot = name.lastIndexOf('.');
    v.put(MediaColumns.TITLE, dot > 0 ? name.substring(0, dot) : name);
  }

  // ---- Insert, update, delete

  @Override
  public Uri insert(Uri uri, ContentValues initial) {
    Target t = target(uri);
    if (t.in == null || t.item()) throw new IllegalArgumentException("Unknown URL " + uri);
    checkVolume(t);
    if (t.volume.equals(MediaStore.VOLUME_INTERNAL)) {
      throw new UnsupportedOperationException("Writing to internal storage is not supported.");
    }
    StrictMode.ThreadPolicy policy = StrictMode.allowThreadDiskWrites();
    List<Uri> changed = new ArrayList<>();
    long id;
    int flag = ContentResolver.NOTIFY_INSERT;
    try {
      synchronized (this) {
        SQLiteDatabase d = db();
        sync(d);
        ContentValues v = writableValues(initial);
        String data = initial == null ? null : initial.getAsString(MediaColumns.DATA);
        String mime = v.getAsString(MediaColumns.MIME_TYPE);
        String name = v.getAsString(MediaColumns.DISPLAY_NAME);
        String relative = v.getAsString(MediaColumns.RELATIVE_PATH);
        if (data != null) {
          String[] at = apart(data);
          if (at == null) throw new IllegalArgumentException("Requested path " + data + " doesn't appear under [" + root() + "]");
          if (relative == null) relative = at[0];
          if (name == null) name = at[1];
        }
        if (mime == null || mime.isEmpty()) {
          String guessed = name == null ? null : mimeOf(name);
          boolean fits = guessed != null && !guessed.equals("application/octet-stream")
              && (t.in.type == null || guessed.startsWith(t.in.type + "/"));
          mime = fits ? guessed : t.in.defaultMime != null ? t.in.defaultMime : guessed != null ? guessed : "application/octet-stream";
        }
        if (t.in.type != null && !mime.toLowerCase(Locale.ROOT).startsWith(t.in.type + "/")) {
          throw new IllegalArgumentException("MIME type " + mime + " cannot be inserted into " + uri
              + "; expected MIME type under " + t.in.type + "/*");
        }
        if (name == null || name.isEmpty()) name = String.valueOf(SimClock.currentTimeMillis());
        name = android.os.FileUtils.buildValidFatFilename(name);
        relative = relativePath(relative == null || relative.isEmpty() ? t.in.folder : relative);
        checkFolder(uri, relative, allowed(t.in, mime));
        boolean pending = flag(v, MediaColumns.IS_PENDING), trashed = flag(v, MediaColumns.IS_TRASHED);
        File dir = folder(relative);
        dir.mkdirs();
        name = unique(dir, mime, name, null);
        long now = SimClock.currentTimeMillis() / 1000;
        Long expires = trashed ? Long.valueOf(now + TRASHED_SECONDS) : pending ? Long.valueOf(now + PENDING_SECONDS) : null;
        File file = new File(dir, onDisk(name, pending, trashed, expires));
        while (expires != null && rowAt(d, file) >= 0) file = new File(dir, onDisk(name, pending, trashed, ++expires));
        put(v, file, relative, name);
        v.put(MediaColumns.MIME_TYPE, mime);
        v.put(FileColumns.MEDIA_TYPE, mediaType(mime));
        v.put(MediaColumns.IS_PENDING, pending ? 1 : 0);
        v.put(MediaColumns.IS_TRASHED, trashed ? 1 : 0);
        v.put(MediaColumns.DATE_EXPIRES, expires);
        v.put(MediaColumns.OWNER_PACKAGE_NAME, pkg());
        v.put(MediaColumns.DATE_ADDED, now);
        v.put(MediaColumns.DATE_MODIFIED, now);
        long generation = nextGeneration(d);
        v.put(MediaColumns.GENERATION_ADDED, generation);
        v.put(MediaColumns.GENERATION_MODIFIED, generation);
        long there = rowAt(d, file);
        if (there >= 0) {
          // The same name again before anything was written to the first: the row is the same file's, and a device
          // answers with its Uri too.
          d.update(TABLE, v, "_id=" + there, null);
          id = there;
          flag = ContentResolver.NOTIFY_UPDATE;
        } else {
          id = d.insertOrThrow(TABLE, null, v);
        }
        changed.addAll(uris(id, v.getAsInteger(FileColumns.MEDIA_TYPE), v.getAsInteger(MediaColumns.IS_DOWNLOAD) == 1));
      }
    } catch (FileNotFoundException e) {
      throw new IllegalStateException("Failed to build unique file: " + e.getMessage(), e);
    } finally {
      StrictMode.setThreadPolicy(policy);
    }
    tell(changed, flag);
    return uri(t.volume, t.in, id);
  }

  /** [v] without the columns only the provider fills (SIZE, DATE_ADDED, WIDTH...), which it ignores from an app. */
  private static ContentValues writableValues(ContentValues v) {
    ContentValues w = new ContentValues();
    if (v == null) return w;
    for (String key : v.keySet()) {
      Col c = columns().get(key);
      if (c == null || c.readOnly || key.equals(MediaColumns._ID) || key.equals(MediaColumns.DATA)) continue;
      Object o = v.get(key);
      if (o == null) w.putNull(key);
      else if (o instanceof byte[] b) w.put(key, b);
      else if (o instanceof Boolean b) w.put(key, b ? 1 : 0);
      else w.put(key, o.toString());  // the column's type makes a number of it
    }
    return w;
  }

  private static long rowAt(SQLiteDatabase d, File file) {
    try (Cursor c = d.rawQuery("SELECT _id FROM " + TABLE + " WHERE _data=?", new String[] {file.getPath()})) {
      return c.moveToFirst() ? c.getLong(0) : -1;
    }
  }

  @Override
  public int update(Uri uri, ContentValues values, String selection, String[] args) {
    return update(uri, values, ContentResolver.createSqlQueryBundle(selection, args));
  }

  @Override
  public int update(Uri uri, ContentValues initial, Bundle extras) {
    Target t = target(uri);
    if (t.in == null) throw new IllegalArgumentException("Unknown URL " + uri);
    checkVolume(t);
    Bundle args = extras == null ? Bundle.EMPTY : extras;
    StrictMode.ThreadPolicy policy = StrictMode.allowThreadDiskWrites();
    Set<Uri> changed = new LinkedHashSet<>();
    int count = 0;
    try {
      synchronized (this) {
        SQLiteDatabase d = db();
        sync(d);
        List<Long> ids = matching(d, uri, t, args);
        ContentValues v = writableValues(initial);
        String data = initial == null ? null : initial.getAsString(MediaColumns.DATA);
        if (data != null) {
          String[] at = apart(data);
          if (at == null) throw new IllegalArgumentException("Requested path " + data + " doesn't appear under [" + root() + "]");
          if (!v.containsKey(MediaColumns.RELATIVE_PATH)) v.put(MediaColumns.RELATIVE_PATH, at[0]);
          if (!v.containsKey(MediaColumns.DISPLAY_NAME)) v.put(MediaColumns.DISPLAY_NAME, at[1]);
        }
        if (v.isEmpty()) return 0;
        for (long id : ids) {
          changed.addAll(uris(d, id));
          change(d, uri, t, id, new ContentValues(v));
          changed.addAll(uris(d, id));
          count++;
        }
      }
    } catch (FileNotFoundException e) {
      throw new IllegalStateException("Failed to build unique file: " + e.getMessage(), e);
    } finally {
      StrictMode.setThreadPolicy(policy);
    }
    tell(changed, ContentResolver.NOTIFY_UPDATE);
    return count;
  }

  /** One row's change: its file is renamed or moved to where the new name, folder and pending state put it. */
  private void change(SQLiteDatabase d, Uri uri, Target t, long id, ContentValues v) throws FileNotFoundException {
    Row r = row(d, id);
    boolean placed = v.containsKey(MediaColumns.DISPLAY_NAME) || v.containsKey(MediaColumns.RELATIVE_PATH)
        || v.containsKey(MediaColumns.IS_PENDING) || v.containsKey(MediaColumns.IS_TRASHED) || v.containsKey(MediaColumns.MIME_TYPE);
    if (placed) {
      boolean pending = v.containsKey(MediaColumns.IS_PENDING) ? flag(v, MediaColumns.IS_PENDING) : r.pending;
      boolean trashed = v.containsKey(MediaColumns.IS_TRASHED) ? flag(v, MediaColumns.IS_TRASHED) : r.trashed;
      String mime = v.getAsString(MediaColumns.MIME_TYPE);
      String name = v.getAsString(MediaColumns.DISPLAY_NAME);
      // A new extension is a new type, when only the name is given; a type alone keeps the name's extension in step.
      if (mime == null) mime = name == null || mimeOf(name).equals("application/octet-stream") ? r.mime : mimeOf(name);
      if (name == null) name = r.name;
      String relative = v.getAsString(MediaColumns.RELATIVE_PATH);
      relative = relative == null ? r.relative : relativePath(relative);
      if (t.in.type != null && !mime.startsWith(t.in.type + "/")) {
        throw new IllegalArgumentException("MIME type " + mime + " cannot be inserted into " + uri + "; expected MIME type under "
            + t.in.type + "/*");
      }
      if (!relative.equals(r.relative)) checkFolder(uri, relative, allowed(t.in, mime));
      name = android.os.FileUtils.buildValidFatFilename(name);
      File dir = folder(relative);
      dir.mkdirs();
      name = unique(dir, mime, name, r.file.getPath());
      long now = SimClock.currentTimeMillis() / 1000;
      Long expires = trashed ? Long.valueOf(r.trashed && r.expires != null ? r.expires : now + TRASHED_SECONDS)
          : pending ? Long.valueOf(r.pending && r.expires != null ? r.expires : now + PENDING_SECONDS) : null;
      File file = new File(dir, onDisk(name, pending, trashed, expires));
      if (!file.getPath().equals(r.file.getPath())) {
        long there = rowAt(d, file);
        // Only a row whose file was never written: unique() passed over the others.
        if (there >= 0 && there != id) d.delete(TABLE, "_id=" + there, null);
        try {
          if (key(r.file.getPath()).equals(key(file.getPath()))) r.file.renameTo(file);  // only the case: no move to Files.move on a Mac
          else if (r.file.exists()) Files.move(r.file.toPath(), file.toPath());
        } catch (IOException e) {
          throw new IllegalStateException("Failed to rename " + r.file + " to " + file, e);
        }
      }
      put(v, file, relative, name);
      v.put(MediaColumns.MIME_TYPE, mime);
      v.put(FileColumns.MEDIA_TYPE, mediaType(mime));
      v.put(MediaColumns.IS_PENDING, pending ? 1 : 0);
      v.put(MediaColumns.IS_TRASHED, trashed ? 1 : 0);
      v.put(MediaColumns.DATE_EXPIRES, expires);
      v.putNull(SEEN);  // looked at again below, under its new name
    }
    v.put(MediaColumns.GENERATION_MODIFIED, nextGeneration(d));
    d.update(TABLE, v, "_id=" + id, null);
    if (placed) scan(d, id, true);
  }

  @Override
  public int delete(Uri uri, String selection, String[] args) {
    return delete(uri, ContentResolver.createSqlQueryBundle(selection, args));
  }

  @Override
  public int delete(Uri uri, Bundle extras) {
    Target t = target(uri);
    if (t.in == null) throw new IllegalArgumentException("Unknown URL " + uri);
    checkVolume(t);
    StrictMode.ThreadPolicy policy = StrictMode.allowThreadDiskWrites();
    Set<Uri> changed = new LinkedHashSet<>();
    List<Long> ids;
    try {
      synchronized (this) {
        SQLiteDatabase d = db();
        sync(d);
        ids = matching(d, uri, t, extras == null ? Bundle.EMPTY : extras);
        for (long id : ids) {
          changed.addAll(uris(d, id));
          row(d, id).file.delete();
          d.delete(TABLE, "_id=" + id, null);
        }
        if (!ids.isEmpty()) nextGeneration(d);
      }
    } finally {
      StrictMode.setThreadPolicy(policy);
    }
    tell(changed, ContentResolver.NOTIFY_DELETE);
    return ids.size();
  }

  /** The rows [args] select among those the app may change; an item of someone else's throws as a device does. */
  private List<Long> matching(SQLiteDatabase d, Uri uri, Target t, Bundle args) {
    SQLiteQueryBuilder qb = builder(uri, t, args, true);
    List<Long> ids = new ArrayList<>();
    try (Cursor c = qb.query(d, new String[] {"_id"}, args.getString(ContentResolver.QUERY_ARG_SQL_SELECTION),
        args.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS), null, null, null)) {
      while (c.moveToNext()) ids.add(c.getLong(0));
    }
    if (ids.isEmpty() && t.item() && t.in.type != null && row(d, t.id) != null && !owned(d, t.id)) throw refused(d, uri, t);
    return ids;
  }

  private boolean owned(SQLiteDatabase d, long id) {
    return writable() == null || is(d, id, writable());
  }

  private static boolean is(SQLiteDatabase d, long id, String where) {
    try (Cursor c = d.rawQuery("SELECT 1 FROM " + TABLE + " WHERE _id=" + id + (where == null ? "" : " AND " + where), null)) {
      return c.moveToFirst();
    }
  }

  /** What a write to another app's item throws: recoverable (the person can be asked) when the app may at least read it. */
  private SecurityException refused(SQLiteDatabase d, Uri uri, Target t) {
    SecurityException no = new SecurityException(pkg() + " has no access to " + uri);
    if (t.in.type == null || !is(d, t.id, readable())) return no;
    Intent ask = new Intent(MediaStore.CREATE_WRITE_REQUEST_CALL).setPackage(pkg());
    PendingIntent intent = PendingIntent.getActivity(getContext(), 0, ask, PendingIntent.FLAG_IMMUTABLE);
    return new RecoverableSecurityException(no, no.getMessage(),
        new RemoteAction(Icon.createWithResource("android", android.R.drawable.ic_dialog_alert), "Allow", "Allow", intent));
  }

  // ---- Telling observers

  /** An item under every collection that lists it, for the volume it is on and for "external", which holds them all. */
  private static List<Uri> uris(long id, int mediaType, boolean download) {
    List<Uri> all = new ArrayList<>();
    for (String volume : List.of(MediaStore.VOLUME_EXTERNAL_PRIMARY, MediaStore.VOLUME_EXTERNAL)) {
      Kind typed = switch (mediaType) {
        case FileColumns.MEDIA_TYPE_IMAGE -> Kind.IMAGES;
        case FileColumns.MEDIA_TYPE_VIDEO -> Kind.VIDEO;
        case FileColumns.MEDIA_TYPE_AUDIO -> Kind.AUDIO;
        default -> null;
      };
      if (typed != null) all.add(uri(volume, typed, id));
      if (download) all.add(uri(volume, Kind.DOWNLOADS, id));
      all.add(uri(volume, Kind.FILES, id));
    }
    return all;
  }

  private static List<Uri> uris(SQLiteDatabase d, long id) {
    Row r = row(d, id);
    return r == null ? List.of() : uris(id, r.mediaType, r.download);
  }

  private void tell(Collection<Uri> uris, int flag) {
    ContentResolver resolver = getContext().getContentResolver();
    for (Uri u : uris) resolver.notifyChange(u, null, flag);
  }

  // ---- The files

  private record Row(File file, String relative, String name, String mime, int mediaType, boolean pending, boolean trashed,
      boolean download, Long expires, String seen) {}

  private static Row row(SQLiteDatabase d, long id) {
    try (Cursor c = d.rawQuery("SELECT _data, relative_path, _display_name, mime_type, media_type, is_pending, is_trashed, is_download, "
        + "date_expires, " + SEEN + " FROM " + TABLE + " WHERE _id=" + id, null)) {
      if (!c.moveToFirst()) return null;
      return new Row(new File(c.getString(0)), c.getString(1), c.getString(2), c.getString(3), c.getInt(4), c.getInt(5) != 0,
          c.getInt(6) != 0, c.getInt(7) != 0, c.isNull(8) ? null : c.getLong(8), c.getString(9));
    }
  }

  /**
   * Makes the rows agree with /sdcard: a row for every file (the app's own unless it was pushed), what changed read
   * again, what is gone dropped. The apps' own folders (Android/) are none of it. Of files whose paths differ only in
   * case (a Linux host has them, a device does not) one is listed. A device's scan tells observers; so does this,
   * after the answer that found it, from the main thread.
   */
  private void sync(SQLiteDatabase d) {
    Path root = root().toPath();
    Map<String, Known> rows = new HashMap<>();
    try (Cursor c = d.rawQuery("SELECT _id, _data, " + SEEN + " FROM " + TABLE, null)) {
      while (c.moveToNext()) rows.put(key(c.getString(1)), new Known(c.getLong(0), c.getString(1), c.getString(2)));
    }
    Map<String, OnDisk> there = new TreeMap<>();
    if (Files.isDirectory(root)) {
      try {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
            boolean apps = dir.getParent() != null && dir.getParent().equals(root) && dir.getFileName().toString().equalsIgnoreCase("Android");
            return apps ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
            String name = f.getFileName().toString();
            // apksim's own files on their way in (adb push, --sdcard-file, a drop on the window), and what a Mac adds.
            if (!a.isRegularFile() || name.startsWith(".") && (name.endsWith(".adbpush") || name.endsWith(".tabpush") || name.startsWith(".seed"))
                || name.equals(".DS_Store")) {
              return FileVisitResult.CONTINUE;
            }
            String path = f.toString(), key = key(path);
            Known row = rows.get(key);
            OnDisk other = there.get(key);
            if (other == null || row != null && path.equals(row.path)
                || (row == null || !other.path.equals(row.path)) && path.compareTo(other.path) < 0) {
              there.put(key, new OnDisk(path, stamp(a)));
            }
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult visitFileFailed(Path f, IOException e) {
            return FileVisitResult.CONTINUE;  // gone meanwhile
          }
        });
      } catch (IOException e) {
        return;  // the rows as they were
      }
    }
    Set<Uri> inserted = new LinkedHashSet<>(), updated = new LinkedHashSet<>(), deleted = new LinkedHashSet<>();
    rows.forEach((key, row) -> {
      // Never seen on disk: inserted and not written yet, which is no reason to forget it.
      if (there.containsKey(key) || row.seen == null) return;
      deleted.addAll(uris(d, row.id));
      d.delete(TABLE, "_id=" + row.id, null);
    });
    there.forEach((key, file) -> {
      Known row = rows.get(key);
      if (row == null) {
        inserted.addAll(uris(d, found(d, Path.of(file.path))));
      } else if (!file.path.equals(row.path) || !file.stamp.equals(row.seen)) {
        if (!file.path.equals(row.path)) renamed(d, row.id, file.path);
        scan(d, row.id, false);
        updated.addAll(uris(d, row.id));
      }
    });
    if (inserted.isEmpty() && updated.isEmpty() && deleted.isEmpty()) return;
    nextGeneration(d);
    Looper main = Looper.getMainLooper();
    if (main == null) return;
    new Handler(main).post(() -> {
      if (registered != this) return;  // another test's by now
      tell(inserted, ContentResolver.NOTIFY_INSERT);
      tell(updated, ContentResolver.NOTIFY_UPDATE);
      tell(deleted, ContentResolver.NOTIFY_DELETE);
    });
  }

  /** A row as {@link #sync} compares it, and a file. */
  private record Known(long id, String path, String seen) {}

  private record OnDisk(String path, String stamp) {}

  /** The row's file goes by another case of its path now. */
  private static void renamed(SQLiteDatabase d, long id, String path) {
    Row r = row(d, id);
    ContentValues v = new ContentValues();
    String[] at = apart(path);
    if (r.pending || r.trashed) v.put(MediaColumns.DATA, path);  // the name on disk is not the item's
    else put(v, new File(path), at[0], at[1]);
    d.update(TABLE, v, "_id=" + id, null);
  }

  private static String stamp(BasicFileAttributes a) {
    return a.size() + "@" + a.lastModifiedTime().toMillis();
  }

  /** A row for a file that came by itself. */
  private long found(SQLiteDatabase d, Path f) {
    String[] at = apart(f.toString());
    ContentValues v = new ContentValues();
    put(v, f.toFile(), at[0], at[1]);
    String mime = mimeOf(at[1]);
    v.put(MediaColumns.MIME_TYPE, mime);
    v.put(FileColumns.MEDIA_TYPE, hidden(f) ? FileColumns.MEDIA_TYPE_NONE : mediaType(mime));
    if (!pushed(f)) v.put(MediaColumns.OWNER_PACKAGE_NAME, pkg());
    v.put(MediaColumns.DATE_ADDED, SimClock.currentTimeMillis() / 1000);
    long generation = generation(d) + 1;
    v.put(MediaColumns.GENERATION_ADDED, generation);
    v.put(MediaColumns.GENERATION_MODIFIED, generation);
    long id = d.insertOrThrow(TABLE, null, v);
    scan(d, id, true);
    return id;
  }

  /** Behind a dot, or in a folder that is or that has a .nomedia: a file still, but no picture, sound or video. */
  private static boolean hidden(Path f) {
    if (f.getFileName().toString().startsWith(".")) return true;
    Path root = root().toPath();
    for (Path p = f.getParent(); p != null && !p.equals(root); p = p.getParent()) {
      if (p.getFileName().toString().startsWith(".") || Files.exists(p.resolve(".nomedia"))) return true;
    }
    return false;
  }

  /**
   * Fills what a file says of itself: size and time, a picture's size, a movie's or sound's length, size, rate and tags.
   * As on a device nothing reads a pending file's inside until it is published. The row is of the next generation then,
   * which the caller begins (nextGeneration), unless [sameGeneration].
   */
  private void scan(SQLiteDatabase d, long id, boolean sameGeneration) {
    Row r = row(d, id);
    if (r == null) return;
    ContentValues v = new ContentValues();
    BasicFileAttributes a;
    try {
      a = Files.readAttributes(r.file.toPath(), BasicFileAttributes.class);
    } catch (IOException e) {
      return;
    }
    v.put(SEEN, stamp(a));
    v.put(MediaColumns.SIZE, a.size());
    v.put(MediaColumns.DATE_MODIFIED, a.lastModifiedTime().toMillis() / 1000);
    if (!r.pending) {
      for (String c : List.of(MediaColumns.WIDTH, MediaColumns.HEIGHT, MediaColumns.RESOLUTION, MediaColumns.DURATION,
          MediaColumns.ORIENTATION, MediaColumns.BITRATE)) {
        v.putNull(c);
      }
      if (r.mediaType == FileColumns.MEDIA_TYPE_IMAGE) picture(r, v, a);
      else if (r.mediaType == FileColumns.MEDIA_TYPE_VIDEO || r.mediaType == FileColumns.MEDIA_TYPE_AUDIO) recording(r, v, a);
    }
    if (!sameGeneration) v.put(MediaColumns.GENERATION_MODIFIED, generation(d) + 1);
    d.update(TABLE, v, "_id=" + id, null);
  }

  private static void size(ContentValues v, long w, long h) {
    if (w <= 0 || h <= 0) return;
    v.put(MediaColumns.WIDTH, w);
    v.put(MediaColumns.HEIGHT, h);
    v.put(MediaColumns.RESOLUTION, w + "\u00d7" + h);
  }

  private static void picture(Row r, ContentValues v, BasicFileAttributes a) {
    BitmapFactory.Options o = new BitmapFactory.Options();
    o.inJustDecodeBounds = true;
    BitmapFactory.decodeFile(r.file.getPath(), o);
    size(v, o.outWidth, o.outHeight);
    v.put(MediaColumns.DATE_TAKEN, a.lastModifiedTime().toMillis());
    v.put(MediaColumns.ORIENTATION, 0);
    try {
      android.media.ExifInterface exif = new android.media.ExifInterface(r.file.getPath());
      v.put(MediaColumns.ORIENTATION, switch (exif.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 0)) {
        case 6 -> 90;
        case 3 -> 180;
        case 8 -> 270;  // ORIENTATION_ROTATE_90, _180, _270
        default -> 0;
      });
      long taken = exif.getGpsDateTime();
      if (taken <= 0) taken = exif.getDateTimeOriginal();
      if (taken > 0) v.put(MediaColumns.DATE_TAKEN, taken);
    } catch (IOException | RuntimeException e) {
      // a picture without any
    }
  }

  private static void recording(Row r, ContentValues v, BasicFileAttributes a) {
    boolean video = r.mediaType == FileColumns.MEDIA_TYPE_VIDEO;
    v.put(MediaColumns.ARTIST, MediaStore.UNKNOWN_STRING);
    String folder = r.file.getParentFile().getName();
    v.put(MediaColumns.ALBUM, folder);
    long taken = a.lastModifiedTime().toMillis();
    try (MediaFacts f = MediaFacts.file(r.file.getPath())) {
      if (f.number(MediaMetadataRetriever.METADATA_KEY_DURATION) >= 0) {
        v.put(MediaColumns.DURATION, f.number(MediaMetadataRetriever.METADATA_KEY_DURATION));
      }
      if (f.number(MediaMetadataRetriever.METADATA_KEY_BITRATE) > 0) {
        v.put(MediaColumns.BITRATE, f.number(MediaMetadataRetriever.METADATA_KEY_BITRATE));
      }
      if (video) {
        size(v, f.number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), f.number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
        v.put(MediaColumns.ORIENTATION, Math.max(0, f.number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)));
      }
      tag(v, MediaColumns.TITLE, f, MediaMetadataRetriever.METADATA_KEY_TITLE);
      tag(v, MediaColumns.ARTIST, f, MediaMetadataRetriever.METADATA_KEY_ARTIST);
      tag(v, MediaColumns.ALBUM, f, MediaMetadataRetriever.METADATA_KEY_ALBUM);
      tag(v, MediaColumns.ALBUM_ARTIST, f, MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST);
      tag(v, MediaColumns.COMPOSER, f, MediaMetadataRetriever.METADATA_KEY_COMPOSER);
      tag(v, MediaColumns.GENRE, f, MediaMetadataRetriever.METADATA_KEY_GENRE);
      tag(v, MediaColumns.YEAR, f, MediaMetadataRetriever.METADATA_KEY_YEAR);
      if (f.createdMs() > 0) taken = f.createdMs();
    } catch (IOException | RuntimeException e) {
      // a file that is not what its name says
    }
    v.put(MediaColumns.DATE_TAKEN, taken);
    if (video) return;
    String at = "/" + r.relative.toLowerCase(Locale.ROOT);
    boolean any = false;
    for (String[] kind : new String[][] {{AudioColumns.IS_RINGTONE, "/ringtones/"}, {AudioColumns.IS_NOTIFICATION, "/notifications/"},
        {AudioColumns.IS_ALARM, "/alarms/"}, {AudioColumns.IS_PODCAST, "/podcasts/"}, {AudioColumns.IS_AUDIOBOOK, "/audiobooks/"},
        {AudioColumns.IS_RECORDING, "/recordings/"}}) {
      boolean is = at.contains(kind[1]);
      any |= is;
      v.put(kind[0], is ? 1 : 0);
    }
    v.put(AudioColumns.IS_MUSIC, at.contains("/music/") || !any ? 1 : 0);
  }

  private static void tag(ContentValues v, String column, MediaFacts f, int key) {
    String s = f.get(key);
    if (s != null && !s.isEmpty()) v.put(column, s);
  }

  // ---- Opening

  @Override
  public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
    return openFile(uri, mode, null);
  }

  @Override
  public ParcelFileDescriptor openFile(Uri uri, String mode, CancellationSignal signal) throws FileNotFoundException {
    Target t = target(uri);
    if (t.in == null || !t.item()) throw new FileNotFoundException("No item at " + uri);
    checkVolume(t);
    boolean write = mode.contains("w");
    StrictMode.ThreadPolicy policy = StrictMode.allowThreadDiskWrites();
    try {
      File file;
      synchronized (this) {
        SQLiteDatabase d = db();
        sync(d);
        Row r = row(d, t.id);
        if (r == null || t.in.rows() != null && !is(d, t.id, t.in.rows())) throw new FileNotFoundException("No item at " + uri);
        if (write ? !owned(d, t.id) : !is(d, t.id, readable())) throw refused(d, uri, t);
        file = r.file;
      }
      int flags = ParcelFileDescriptor.parseMode(mode);
      if (!write) return ParcelFileDescriptor.open(file, flags);
      file.getParentFile().mkdirs();
      try {
        // On the main thread once the app has closed it: the scan that gives the row its size and tells observers. A
        // query does not wait for it (sync).
        return ParcelFileDescriptor.open(file, flags | ParcelFileDescriptor.MODE_CREATE, new Handler(Looper.getMainLooper()),
            e -> closed(t.id));
      } catch (FileNotFoundException e) {
        throw e;
      } catch (IOException e) {
        throw (FileNotFoundException) new FileNotFoundException(e.getMessage()).initCause(e);
      }
    } finally {
      StrictMode.setThreadPolicy(policy);
    }
  }

  private void closed(long id) {
    if (registered != this) return;
    List<Uri> uris;
    synchronized (this) {
      SQLiteDatabase d = db();
      Row r = row(d, id);
      if (r == null) return;
      boolean changed;
      try {  // unless a query since the close has seen it already (sync)
        changed = !stamp(Files.readAttributes(r.file.toPath(), BasicFileAttributes.class)).equals(r.seen);
      } catch (IOException e) {
        changed = false;
      }
      scan(d, id, !changed);
      if (changed) nextGeneration(d);
      uris = uris(d, id);
    }
    tell(uris, ContentResolver.NOTIFY_UPDATE);
  }

  /** ContentResolver.loadThumbnail: a JPEG no larger than asked, of a picture or of a video's first frame. */
  @Override
  public AssetFileDescriptor openTypedAssetFile(Uri uri, String type, Bundle opts, CancellationSignal signal) throws FileNotFoundException {
    Point wanted = opts == null ? null : opts.getParcelable(ContentResolver.EXTRA_SIZE);
    if (wanted == null || type == null || !type.startsWith("image/")) return super.openTypedAssetFile(uri, type, opts, signal);
    String path;
    try (ParcelFileDescriptor there = openFile(uri, "r", signal)) {  // the checks of any reader
      synchronized (this) {
        path = row(db(), target(uri).id).file.getPath();
      }
    } catch (FileNotFoundException e) {
      throw e;
    } catch (IOException e) {
      throw new FileNotFoundException(e.getMessage());
    }
    StrictMode.ThreadPolicy policy = StrictMode.allowThreadDiskWrites();
    try {
      Bitmap b = thumbnail(path, Math.max(1, wanted.x), Math.max(1, wanted.y));
      if (b == null) throw new FileNotFoundException("Failed to create thumbnail for " + uri);
      File f = File.createTempFile("thumbnail", ".jpg");
      try (OutputStream out = Files.newOutputStream(f.toPath())) {
        b.compress(Bitmap.CompressFormat.JPEG, 90, out);
      }
      AssetFileDescriptor afd = new AssetFileDescriptor(ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY), 0,
          AssetFileDescriptor.UNKNOWN_LENGTH);
      f.delete();  // open, so still readable
      return afd;
    } catch (FileNotFoundException e) {
      throw e;
    } catch (IOException e) {
      throw new FileNotFoundException(e.getMessage());
    } finally {
      StrictMode.setThreadPolicy(policy);
    }
  }

  private static Bitmap thumbnail(String path, int w, int h) throws IOException {
    try (MediaFacts f = MediaFacts.file(path)) {
      if (f.video()) return f.thumbnail(w, h);
    }
    BitmapFactory.Options o = new BitmapFactory.Options();
    o.inJustDecodeBounds = true;
    BitmapFactory.decodeFile(path, o);
    if (o.outWidth <= 0) return null;
    float scale = Math.min(1f, Math.min((float) w / o.outWidth, (float) h / o.outHeight));
    o.inJustDecodeBounds = false;
    o.inSampleSize = Math.max(1, Integer.highestOneBit((int) (1 / scale)));
    Bitmap b = BitmapFactory.decodeFile(path, o);
    if (b == null || scale == 1f) return b;
    float rest = Math.min(1f, Math.min((float) w / b.getWidth(), (float) h / b.getHeight()));
    return Bitmap.createScaledBitmap(b, Math.max(1, Math.round(b.getWidth() * rest)), Math.max(1, Math.round(b.getHeight() * rest)), true);
  }

  // ---- MediaStore's calls

  @Override
  public Bundle call(String method, String arg, Bundle extras) {
    Bundle out = new Bundle();
    switch (method) {
      case "get_version" -> out.putString(Intent.EXTRA_TEXT, Build.VERSION.SDK_INT + ":apksim");
      case "get_generation" -> {
        synchronized (this) {
          SQLiteDatabase d = db();
          sync(d);
          out.putLong(Intent.EXTRA_INDEX, generation(d));
        }
      }
      // MediaStore.scanFile, behind MediaScannerConnection: the file's item.
      case "scan_file" -> {
        String path = arg;
        if (path == null && extras != null && extras.get(Intent.EXTRA_STREAM) instanceof Uri u) path = u.getPath();
        synchronized (this) {
          SQLiteDatabase d = db();
          sync(d);
          String[] at = path == null ? null : apart(path);
          long id = at == null ? -1 : rowAt(d, new File(folder(at[0]), at[1]));
          if (id >= 0) out.putParcelable(Intent.EXTRA_STREAM, uris(d, id).get(0));
        }
      }
      case "scan_volume", "wait_for_idle", "run_idle_maintenance" -> {
        synchronized (this) {
          sync(db());
        }
      }
      case "create_write_request", "create_trash_request", "create_favorite_request", "create_delete_request" ->
          throw new UnsupportedOperationException("MediaStore." + method + ": apksim has no dialog for it (the app's own items need none)");
      default -> throw new UnsupportedOperationException("MediaStore call " + method + " is not in apksim");
    }
    return out;
  }
}
